"""Shared external observations for FEAT096 cases; no product state is reconstructed.

Optional deployment bindings describe real administrative HTTP operations. They are
never allowed to supply a test verdict. All assertions use independently queried
product/Broker/Agent observations. Credentials are resolved from environment only.
"""
from contextlib import contextmanager
import json
import os
from pathlib import Path
import time
import uuid
from urllib.parse import quote, urlsplit

from journey import save_safe, query_invariants

CALLER = 'http://127.0.0.1:18191'
TERMINAL = {'COMPLETED', 'FAILED', 'REJECTED', 'CANCELED'}


class PrerequisiteError(ValueError):
    """The scenario was not entered; never convert this into PASS or product FAIL."""


def require(condition, message):
    if not condition:
        raise PrerequisiteError(message)


def wait_for(read, predicate, seconds=30):
    deadline = time.monotonic() + seconds
    while True:
        value = read()
        if predicate(value) or time.monotonic() >= deadline:
            return value
        time.sleep(.2)


def states(query):
    return {c.get('targetAgentId'): c.get('runtimeState') for c in query.get('childResults', [])}


def children(query):
    return {c.get('targetAgentId'): c for c in query.get('childResults', [])}


def unique_requests(events, phase=None):
    return list({e.get('messageId'): e for e in events if e['topic'].endswith('_req')
                 and (phase is None or e.get('phase') == phase)}.values())


def no_invoke(before, after, targets=None):
    targets = list(before) if targets is None else targets
    return bool(targets) and all(t in before and t in after
        and before[t]['processId'] == after[t]['processId']
        and before[t]['invoked'] == after[t]['invoked']
        and before[t]['injectedFailures'] == after[t]['injectedFailures'] for t in targets)


class Bindings:
    """Deployment-specific public admin/observation bindings, not test plugins.

    Each operation is one real HTTP request: url, optional body, headersEnv and
    expectedStatus. No shell, Python expressions or provider-supplied PASS flags.
    JSON templates accept whole-value ${name} only, preserving input types.
    The deployment must supply the missing public contracts; an absent binding
    reports its exact name as a prerequisite error before mutating any state.
    """
    def __init__(self, v):
        self.v = v
        from deployment_controls import LocalControls
        self.local = LocalControls(v)
        path = os.environ.get('FEAT096_BINDINGS')
        self.data = json.loads(Path(path).read_text(encoding='utf-8-sig')) if path else {}
        require(self.data.get('schemaVersion', 1) == 1, 'Unsupported binding schema')
        from journey import register_secret
        for operation in self.data.get('operations',{}).values():
            for variable in operation.get('headersEnv',{}).values():
                register_secret(os.environ.get(variable,''))

    def need(self, *names):
        for name in names:
            require(name in self.data.get('operations', {}) or name in self.local.OPERATIONS,
                    'Missing public binding: ' + name)

    def has(self, name):
        return name in self.data.get('operations', {}) or name in self.local.OPERATIONS

    def value(self, name):
        require(name in self.data.get('values', {}), 'Missing deployment value: ' + name)
        return self.data['values'][name]

    def call(self, name, **variables):
        self.need(name)
        if name not in self.data.get('operations', {}):
            return self.local.call(name, variables)
        spec = self.data['operations'][name]
        def resolve(value):
            if isinstance(value, str) and value.startswith('${') and value.endswith('}'):
                key = value[2:-1]
                require(key in variables, 'Missing binding input: ' + key)
                return variables[key]
            if isinstance(value, dict):
                return {k: resolve(v) for k, v in value.items()}
            if isinstance(value, list):
                return [resolve(v) for v in value]
            return value
        url = spec['url']
        for key, value in variables.items():
            if isinstance(value, (str, int)):
                url = url.replace('${' + key + '}', quote(str(value), safe=''))
        parsed = urlsplit(url)
        require(parsed.scheme in {'http', 'https'} and parsed.hostname and not parsed.username
                and '${' not in url, 'Invalid public binding URL')
        headers = {}
        for header, variable in spec.get('headersEnv', {}).items():
            require(bool(os.environ.get(variable)), 'Missing credential environment: ' + variable)
            headers[header] = os.environ[variable]
            from journey import register_secret
            register_secret(headers[header])
        body = resolve(spec['body']) if 'body' in spec else None
        method = spec.get('method', 'POST' if body is not None else 'GET')
        require(method in {'GET', 'POST', 'PUT', 'DELETE'}, 'Unsupported binding HTTP method')
        from urllib.request import Request, build_opener, HTTPRedirectHandler
        from urllib.error import HTTPError
        class NoRedirect(HTTPRedirectHandler):
            def redirect_request(self, *args):
                return None
        request = Request(url, data=None if body is None else json.dumps(body).encode(),
                          headers={'Content-Type': 'application/json', **headers}, method=method)
        try:
            response = build_opener(NoRedirect).open(request, timeout=8)
        except HTTPError as error:
            response = error
        with response:
            status, raw = response.status, response.read(1024 * 1024 + 1)
        require(len(raw) <= 1024 * 1024, 'Public binding response exceeds observation bound')
        result = json.loads(raw) if raw else {}
        require(status in spec.get('expectedStatus', [200]), 'Public binding HTTP failure: ' + name)
        return result


class Case:
    def __init__(self, s, v, name, output, real=True):
        self.s, self.v, self.name, self.output = s, v, name, output
        self.id = 'feat096-' + uuid.uuid4().hex
        v.IDENTITY_MODE = 'real' if real else 'unissued'
        self.headers = v.identity_headers()
        if name in {'tokenDeadlineBudget','tokenExpireBeforeDirect','tokenExpireBeforeExec'}:
            from identity_controls import issue_short
            self.headers['x-origin-authorization'] = issue_short()
            from journey import register_secret
            register_secret(self.headers['x-origin-authorization'])
        self.token = self.headers['x-origin-authorization']
        self.targets = list(s.TARGETS)
        self.binding = Bindings(v)
        self.evidence = {'case': name, 'runId': self.id, 'passed': False, 'checks': {}, 'snapshots': []}
        self.restorers = [self.binding.local.close]
        self.submissions = []

    def __enter__(self):
        self.previous = os.environ.get('FEAT096_EXPECTED_AUTHORIZATION')
        os.environ['FEAT096_EXPECTED_AUTHORIZATION'] = self.token
        try:
            for port in (18097, 18098):
                url = f'http://127.0.0.1:{port}/_demo/expected-authorization'
                status, result = self.v.request(url, {}, self.headers)
                require(status == 200 and result.get('configured') is True, 'Token observer unavailable')
                self.restorers.append(lambda url=url: self.clear_observer(url))
            self.checkpoint = self.s.broker('checkpoint')
            self.before = self.v.execution_counts()
            self.rpc_before = self.v.rdc_observations()
            return self
        except Exception:
            self.__exit__(*__import__('sys').exc_info())
            raise

    def clear_observer(self, url):
        status, result = self.v.request(url, {})
        require(status == 200 and result.get('configured') is False, 'Token observer cleanup failed')

    def __exit__(self, kind, error, trace):
        failures = []
        for restore in reversed(self.restorers):
            try:
                restore()
            except Exception as cleanup_error:
                failures.append(type(cleanup_error).__name__)
        self.evidence['cleanup'] = {'success': not failures, 'errors': failures}
        if error:
            self.evidence.update(passed=False, fixtureErrorType=kind.__name__,
                prerequisite=str(error) if isinstance(error, PrerequisiteError) else 'Observation failed')
        if failures:
            self.evidence['passed'] = False
        if self.previous is None:
            os.environ.pop('FEAT096_EXPECTED_AUTHORIZATION', None)
        else:
            os.environ['FEAT096_EXPECTED_AUTHORIZATION'] = self.previous
        save_safe(self.output, self.evidence, self.token)
        if failures and not error:
            raise PrerequisiteError('Owned fixture restoration failed')

    def check(self, name, condition):
        self.evidence['checks'][name] = bool(condition)

    def finish(self):
        checks = self.evidence['checks']
        require(bool(checks), 'No Oracle evaluated')
        from acceptance_policy import finalize
        finalize(self.evidence)

    def scan(self):
        result = self.s.broker('scan', checkpoint=self.checkpoint)
        require(result.get('complete') is True, 'Incomplete Broker observation')
        self.evidence['events'] = result['events']
        self.evidence['requestCountPhysical'] = sum(e['topic'].endswith('_req') for e in result['events'])
        self.evidence['requestCountLogical'] = len(unique_requests(result['events']))
        return result['events']

    def calls(self):
        calls = self.v.rdc_delta(self.rpc_before, self.v.rdc_observations())
        self.evidence['rdcCalls'] = calls
        return calls

    def submit(self, single=False, targets=None, headers=None, stream=False, timeout=60000, body=None):
        targets = self.targets if targets is None else targets
        payload = {'input': self.v.INPUT + '\n调用标识：' + self.id,
                   'contextId': self.id, 'stream': stream}
        payload.update({'agentId': targets[0]} if single else
                       {'targets': [{'agentId': t} for t in targets], 'timeoutMillis': timeout})
        payload.update(body or {})
        status, submitted = self.v.request(CALLER + '/demo/' + ('single' if single else 'batches'),
                                           payload, self.headers if headers is None else headers)
        self.evidence.setdefault('submissions', []).append({'httpStatus': status, 'submission': submitted})
        require(status == 202 and submitted.get('observationUrl'), 'Demo did not submit product call')
        self.submissions.append(submitted)
        return submitted

    def observation(self, submitted):
        status, result = self.v.request(CALLER + submitted['observationUrl'])
        require(status == 200, 'Process observation unavailable')
        self.evidence['observation'] = result
        return result

    def query(self, submitted):
        parent = submitted.get('parentInvocationId')
        if parent:
            status, result = self.v.request(CALLER + '/demo/batches/' + parent, headers=self.headers)
        else:
            # No process-local result is accepted as persistent single-call query.
            result = self.binding.call('querySingle', observationId=submitted['observationId'], contextId=self.id)
            status = 200
        self.evidence['queryStatus'] = status
        self.evidence['productQuery'] = result
        if status == 200:
            snapshots = self.evidence['snapshots']
            if not snapshots or snapshots[-1]['query'] != result:
                snapshots.append({'atMillis': int(time.time()*1000), 'query': result})
            self.evidence['querySampleCount'] = self.evidence.get('querySampleCount',0)+1
        return result if status == 200 else {}

    def await_finished(self, submitted, seconds=140):
        return wait_for(lambda: self.observation(submitted), lambda o: o.get('finished') is True, seconds)

    def working_witnesses(self, submitted, seconds=35):
        """Observe actual Tasks independently; keep defective query as a separate Oracle."""
        from journey import running_task_witnesses, task_evidence
        parent = submitted['parentInvocationId']
        def read():
            query = self.query(submitted)
            rows = running_task_witnesses(self.s, self.scan(), parent, self.targets)
            tasks = task_evidence(self.s, self.v, rows, self.headers) if rows else []
            counts = self.v.execution_counts()
            self.evidence.update(independentTaskWitnesses=rows, actualWorkingTasks=tasks,
                                 workingWindowCounts=counts)
            ready = len(rows) == len(self.targets) and all(
                t['task'].get('id') == t['requestedTaskId']
                and t['task'].get('status', {}).get('state') == 'TASK_STATE_WORKING'
                and counts[t['target']].get('waiting') == 1 for t in tasks)
            return query, rows, ready
        query, rows, ready = wait_for(read, lambda value: value[2], seconds)
        require(ready, 'Original real Tasks must be working before fault')
        query = self.query(submitted)
        self.stable_query(query, parent)
        # A3/A15 explicitly require the real WORKING state and original child
        # association. FEAT does not freeze when runtimeTaskId becomes visible.
        self.check('queryRepresentsWorkingChildren', all(any(
            q.get('targetAgentId') == row['targetAgentId']
            and q.get('childInvocationId') == row['childInvocationId']
            and q.get('runtimeState') == 'WORKING'
            for q in query.get('childResults', [])) for row in rows))
        return query, rows

    def await_query(self, submitted, predicate, seconds=140):
        return wait_for(lambda: self.query(submitted), predicate, seconds)

    def baseline(self, targets=None):
        rows = []
        for target in targets or self.targets:
            status, result = self.v.request('http://127.0.0.1:18096/v2/authorization/invocations:check',
                {'requestId': self.id + '-' + target, 'callerAgentId': 'travel-mainplan',
                 'targetAgentIds': [target], 'conversationId': self.id, 'operation': 'SendMessage'},
                {**self.headers, 'X-Tenant-ID': os.environ.get('AGENT_BUS_TENANT', 'feat096')})
            actual = result.get('results', [])
            rows.append({'target': target, 'httpStatus': status, 'actualAllow': status == 200
                and result.get('allAllowed') is True and len(actual) == 1
                and actual[0].get('agentId') == target and actual[0].get('allowed') is True
                and actual[0].get('code') != 'BYPASSED'})
        self.evidence['baseline'] = rows
        require(all(r['actualAllow'] for r in rows), 'Real per-target allow baseline unavailable')

    def hold(self, targets=None, action='hold'):
        for target in targets or self.targets:
            port = self.s.PORTS[target]
            url = f'http://127.0.0.1:{port}/demo/execution/control'
            status, result = self.v.request(url, {'id': self.id, 'action': action})
            require(status == 200 and result.get('controlId') == self.id, 'Business gate unavailable')
            def restore(url=url):
                status, current = self.v.request(url.rsplit('/control', 1)[0])
                require(status == 200, 'Business control cleanup observation unavailable')
                if current.get('controlId') == '' and current.get('waiting') == 0:
                    return  # A verified owned leaf restart discarded this process-local gate.
                self.v.request(url, {'id': self.id, 'action': 'release'})
                value = wait_for(lambda: self.v.request(url.rsplit('/control', 1)[0])[1],
                                 lambda x: x.get('waiting') == 0, 15)
                require(value.get('waiting') == 0, 'Business gate still occupied')
                status, value = self.v.request(url, {'id': self.id, 'action': 'reset'})
                require(status == 200 and not value.get('controlId'), 'Business gate reset failed')
            self.restorers.append(restore)

    def release(self, targets=None):
        for t in targets or self.targets:
            status, _ = self.v.request(f'http://127.0.0.1:{self.s.PORTS[t]}/demo/execution/control',
                                      {'id': self.id, 'action': 'release'})
            require(status == 200, 'Business gate release failed')

    @contextmanager
    def control(self, name, **inputs):
        """Real dependency/admin operation with explicit restoration and hit observation."""
        self.binding.need(name + '.arm', name + '.observe', name + '.restore')
        variables = dict(runId=self.id, **inputs)
        restored = False
        def restore():
            nonlocal restored
            if not restored:
                self.binding.call(name + '.restore', **variables)
                restored = True
        self.restorers.append(restore)
        try:
            self.binding.call(name + '.arm', **variables)
            yield lambda: self.binding.call(name + '.observe', **variables)
        finally:
            restore()

    @contextmanager
    def transport_fault(self, mode):
        url = 'http://127.0.0.1:18097/_demo/transport-fault'
        status, _ = self.v.request(url, {'id': self.id, 'mode': mode})
        require(status == 200, 'RDC transport fault unavailable')
        try:
            yield
        finally:
            status, _ = self.v.request(url, {'id': self.id, 'mode': 'clear'})
            require(status == 200, 'RDC transport fault cleanup failed')

    def restart_caller(self):
        from owned_restart import restart
        transitions = self.evidence.setdefault('transitions', [])
        driver = self.s.lifecycle_driver
        return restart(driver, self.s.ROOT, 'mainplan', driver.owned('mainplan'), transitions)

    def stable_query(self, query, parent, targets=None):
        self.check('originalOrderedMembers', query_invariants(query, parent, targets or self.targets))
