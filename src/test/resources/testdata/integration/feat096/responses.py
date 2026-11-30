"""FEAT096 A10/A22: actual in-flight business responses survive permission outage."""
import os
import time
import uuid
from http.client import RemoteDisconnected
from urllib.error import URLError

from journey import (completed_task_associations, phase_shape, query_invariants,
                     save_safe, task_evidence, running_task_witnesses)


def response_checks(events, calls, original, final, tasks, targets, before, after, execs, witnesses=None):
    parent = original.get('parentInvocationId')
    children = original.get('childResults', []) if witnesses is None else witnesses
    responses = [e for e in events if e['topic'].endswith(('_resp_in', '_resp_out'))]
    incoming = [e for e in responses if e['topic'].endswith('_resp_in')]
    outgoing = [e for e in responses if e['topic'].endswith('_resp_out')]

    def same_child(left, right):
        return (left.get('targetAgentId'), left.get('childInvocationId'), left.get('runtimeTaskId')) == (
            right.get('targetAgentId'), right.get('childInvocationId'), right.get('runtimeTaskId'))

    def for_child(event, child):
        # Correlation is the response contract. Request-side inline metadata need
        # not be repeated in responses; if present it must not contradict it.
        matching = [e for e in execs if e.get('parentInvocationId') == parent
                    and e.get('childInvocationId') == child.get('childInvocationId')
                    and e.get('targetServiceId') == child.get('targetAgentId')]
        return (bool(matching) and event.get('correlationId')
                and any(event['correlationId'] == e.get('correlationId') for e in matching)
                and event.get('taskId') == child.get('runtimeTaskId')
                and event.get('parentInvocationId', parent) == parent
                and event.get('childInvocationId', child.get('childInvocationId')) == child.get('childInvocationId'))

    return {
        'originalThreeTasksCompleted': len(children) == 3 and query_invariants(final, parent, targets)
            and final.get('lifecycle') == 'SETTLED' and final.get('outcome') == 'ALL_SUCCEEDED'
            and len(final.get('childResults', [])) == 3
            and all(same_child(a, b) for a, b in zip(children, final.get('childResults', [])))
            and completed_task_associations(final.get('childResults', []), tasks, targets),
        'responsesTraverseBothDirections': len(children) == 3 and all(any(
            for_child(sent, child) and sent.get('correlationId') and any(
                for_child(received, child) and received.get('correlationId') == sent['correlationId']
                and received.get('storeTimestamp', -1) >= sent.get('storeTimestamp', 0)
                for received in outgoing) for sent in incoming) for child in children),
        'noPermissionRecheck': not any(e['path'].endswith('/invocations:check')
            for role in calls.values() for e in role),
        'noNewRequestOrDelivery': not any(e['topic'].endswith(('_req', '_deliver')) for e in events),
        'sameBusinessProcessesWithoutGateExpiry': set(before) == set(after) == set(targets)
            and all(before[t]['processId'] == after[t]['processId']
                    and before[t]['holdTimeouts'] == after[t]['holdTimeouts']
                    and before[t]['injectedFailures'] == after[t]['injectedFailures']
                    and after[t]['invoked'] - before[t]['invoked'] == 1 for t in targets),
    }


def run_response_compatible(s, v, output):
    v.IDENTITY_MODE = 'real'
    headers = v.identity_headers()
    token = headers['x-origin-authorization']
    targets = list(s.TARGETS)
    identifier = 'response-' + str(uuid.uuid4())
    observer = 'http://127.0.0.1:18097'
    controls = []
    fault_owned = False
    evidence = {'case': 'wireResponseCompatible', 'passed': False}
    previous_expected = os.environ.get('FEAT096_EXPECTED_AUTHORIZATION')
    os.environ['FEAT096_EXPECTED_AUTHORIZATION'] = token

    def control(target, action):
        status, value = v.request(f'http://127.0.0.1:{s.PORTS[target]}/demo/execution/control',
                                 {'id': identifier, 'action': action})
        if status != 200 or value.get('controlId') not in (identifier, ''):
            raise ValueError('Owned business control unavailable')
        return value

    try:
        initial = v.rdc_observations()
        if any(r.get('transportFault') or r.get('responseGate') or r.get('heldResponses')
               for r in initial.values()):
            raise ValueError('Other RDC fault present')
        before = v.execution_counts()
        if set(before) != set(targets) or any(not c.get('controlsEnabled') or c.get('controlId')
                or c.get('waiting') or c.get('delayMillis') or c.get('failExecution') for c in before.values()):
            raise ValueError('Idle business controls required on all leaves')
        for target in targets:
            control(target, 'hold')
            controls.append(target)
        start = s.broker('checkpoint')
        status, submission = v.request('http://127.0.0.1:18191/demo/batches', {
            'targets': [{'agentId': t} for t in targets], 'input': v.INPUT,
            'contextId': identifier, 'stream': False, 'timeoutMillis': 120000}, headers)
        evidence.update(httpStatus=status, submission=submission)
        if status != 202:
            raise ValueError('In-flight batch prerequisite not reached')
        parent = submission['parentInvocationId']
        query_url = 'http://127.0.0.1:18191/demo/batches/' + parent
        deadline = time.monotonic() + 70
        original = {}
        while time.monotonic() < deadline:
            query_status, original = v.request(query_url)
            counts = v.execution_counts()
            scan = s.broker('scan', checkpoint=start)
            if scan.get('complete') is not True:
                raise ValueError('Pre-fault Broker interval incomplete')
            witnesses = running_task_witnesses(s, scan['events'], parent, targets)
            evidence['independentTaskWitnesses'] = witnesses
            if (query_status == 200 and len(witnesses) == 3
                    and all(counts[t].get('waiting') == 1 for t in targets)):
                break
            _, observation = v.request('http://127.0.0.1:18191' + submission['observationUrl'])
            if observation.get('failure'):
                break
            time.sleep(.25)
        else:
            raise ValueError('In-flight task window not reached')
        if not (query_status == 200 and len(witnesses) == 3
                and all(counts[t].get('waiting') == 1 for t in targets)):
            raise ValueError('In-flight task window not reached')
        original_tasks = task_evidence(s, v, witnesses, headers)
        if len(original_tasks) != 3 or not all(x['task'].get('id') == x['requestedTaskId']
                and x['task'].get('status', {}).get('state') == 'TASK_STATE_WORKING' for x in original_tasks):
            raise ValueError('Actual working Tasks not confirmed')
        scan = s.broker('scan', checkpoint=start)
        if scan.get('complete') is not True:
            raise ValueError('Pre-fault Broker interval incomplete')
        requests = [e for e in scan['events'] if e['topic'].endswith('_req')]
        shape, phases, _ = phase_shape(requests, 3, targets)
        if not shape or any(e.get('parentInvocationId') != parent for e in requests):
            raise ValueError('Actual AUTH and EXEC prerequisite not reached')
        evidence.update(originalQuery=original, actualWorkingTasks=original_tasks,
                        requestPhaseCounts=phases, requestsBeforeFault=requests)
        execs = [e for e in requests if e.get('phase') == 'EXEC']
        # Take the expensive Broker checkpoint before arming the bounded fault.
        # All business Tasks remain held throughout this operation.
        checkpoint = s.broker('checkpoint')
        fault_owned = True
        status, result = v.request(observer + '/_demo/transport-fault',
                                  {'id': identifier, 'mode': 'disconnect'})
        if status != 200 or result.get('configured') is not True:
            raise ValueError('Relay permission fault unavailable')
        canary = identifier + '-canary'
        rpc_start = v.rdc_observations()
        try:
            v.request(observer + '/v2/authorization/invocations:check', {
                'requestId': canary, 'conversationId': identifier, 'callerAgentId': 'travel-mainplan',
                'targetAgentIds': [targets[0]], 'operation': 'SendMessage'}, headers)
        except (URLError, RemoteDisconnected, ConnectionError):
            pass
        current = v.rdc_observations()
        hits = [e for e in v.rdc_delta(rpc_start, current)['relay']
                if e.get('faultId') == identifier and e.get('correlation', {}).get('requestId') == canary]
        if len(hits) != 1 or hits[0].get('upstreamContacted') is not False or hits[0].get('faultMode') != 'disconnect':
            raise ValueError('Connection fault not proven')
        evidence['faultCanary'] = hits
        expiry = current['relay']['transportFault']['expiresAt']
        rpc_before = v.rdc_observations()  # Exclude the explicit canary from product call counts.
        for target in targets:
            control(target, 'release')
        deadline = time.time() + 240
        renewals = []
        evidence['faultLeaseRenewals'] = renewals
        final = {}
        while time.time() < deadline:
            _, final = v.request(query_url)
            tasks = task_evidence(s, v, witnesses, headers)
            if all(t['task'].get('status', {}).get('state') == 'TASK_STATE_COMPLETED' for t in tasks):
                # The query above predates the independent Task observations.
                # Observe asynchronous projection, without imposing an FEAT SLA.
                _, final = v.request(query_url)
                if final.get('lifecycle') == 'SETTLED':
                    break
            if time.time() >= expiry - 20:
                if time.time() >= expiry:
                    raise ValueError('Continuous fault lease lost')
                old_expiry = expiry
                status, renewed = v.request(observer + '/_demo/transport-fault',
                                           {'id': identifier, 'mode': 'disconnect'})
                current = v.rdc_observations()
                expiry = current['relay'].get('transportFault', {}).get('expiresAt', 0)
                if status != 200 or renewed.get('configured') is not True or time.time() >= old_expiry:
                    raise ValueError('Continuous owned fault renewal failed')
                renewals.append({'previousExpiry': old_expiry, 'renewedAt': time.time(), 'expiresAt': expiry})
            time.sleep(.25)
        tasks = task_evidence(s, v, witnesses, headers)
        scan = s.broker('scan', checkpoint=checkpoint)
        after, current = v.execution_counts(), v.rdc_observations()
        if scan.get('complete') is not True:
            raise ValueError('Response Broker interval incomplete')
        if time.time() >= expiry or current['relay'].get('transportFault', {}).get('id') != identifier:
            raise ValueError('Required fault expired before response observation completed')
        calls = v.rdc_delta(rpc_before, current)
        checks = response_checks(scan['events'], calls, original, final, tasks, targets, before, after, execs, witnesses)
        checks['initialQueryRepresentsWorkingChildren'] = query_invariants(original, parent, targets) and all(any(
            q.get('targetAgentId') == w['targetAgentId'] and q.get('childInvocationId') == w['childInvocationId']
            and q.get('runtimeState') == 'WORKING'
            for q in original.get('childResults', [])) for w in witnesses)
        checks['calleeNotFaulted'] = not current['callee'].get('transportFault')
        evidence.update(checks=checks, passed=all(checks.values()), finalQuery=final, actualTasks=tasks,
                        events=scan['events'], rdcCalls=calls, executionBefore=before, executionAfter=after,
                        faultExpiresAt=expiry, observedAt=time.time())
        if final.get('lifecycle') != 'SETTLED' and not checks['originalThreeTasksCompleted']:
            evidence['notEvaluatedChecks'] = {'originalThreeTasksCompleted':
                'Projection did not settle within the observation budget; FEAT defines no completion SLA.'}
            if all(value for key, value in checks.items() if key != 'originalThreeTasksCompleted'):
                evidence.update(status='BLOCKED', blockingReason=
                    evidence['notEvaluatedChecks']['originalThreeTasksCompleted'])
    except Exception as error:
        evidence.update(passed=False, fixtureErrorType=type(error).__name__,
                        fixtureError='Response compatibility prerequisite or observation failed')
        raise
    finally:
        errors = []
        if fault_owned:
            try:
                status, _ = v.request(observer + '/_demo/transport-fault', {'id': identifier, 'mode': 'clear'})
                if status != 200:
                    errors.append('relay-fault')
            except (OSError, ValueError):
                errors.append('relay-fault')
        for target in controls:
            try:
                control(target, 'release')
                deadline = time.monotonic() + 3
                while time.monotonic() < deadline and v.execution_counts()[target].get('waiting'):
                    time.sleep(.1)
                value = control(target, 'reset')
                if value.get('controlId') or value.get('waiting'):
                    errors.append(target)
            except (OSError, ValueError):
                errors.append(target)
        if errors:
            evidence.update(passed=False, fixtureError='Owned fault/control cleanup failed', cleanup=errors)
        if previous_expected is None:
            os.environ.pop('FEAT096_EXPECTED_AUTHORIZATION', None)
        else:
            os.environ['FEAT096_EXPECTED_AUTHORIZATION'] = previous_expected
        save_safe(output, evidence, token)
        if errors:
            raise RuntimeError('Owned response fixture cleanup required')
