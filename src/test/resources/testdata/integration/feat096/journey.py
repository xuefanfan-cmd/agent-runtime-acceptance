"""Document-derived real-service journeys. No fabricated verdicts or business responses."""
import json
import os
import re
import time
import uuid
from urllib.parse import urlencode

CASES = {
    'flowBatchTwo': (2, False, 'success'),
    'wireRelayToken': (3, False, 'relay-token'),
    'wireExecToken': (3, False, 'exec-token'),
    'wireAuthCorrelation': (3, False, 'correlation'),
    'queryChild': (3, False, 'query-child'),
    'stateAllSucceeded': (3, False, 'all-succeeded'),
}

# Draft paths are deliberately not exposed as implemented acceptance methods.
# Their remaining Oracles are tracked in the existing design, not waived here.
DRAFT_CASES = {
    'flowBatchThree': (3, False, 'success'),  # caller RPC=0 and durable admission
    'directOutcomeAllow': (1, True, 'success'),  # final DIRECT encoding/parameter compatibility
    'directBatchOneAllow': (1, False, 'success'),
    'authIdentityInvalid': (3, False, 'AUTH_INVALID'),
}


def checked_requests(events, parent, observation, context):
    candidates = [e for e in events if e['topic'].endswith('_req')]
    return [e for e in candidates if (parent and e.get('parentInvocationId') == parent)
            or (observation and e.get('traceId') == observation)
            or (context and e.get('contextId') == context)]


def phase_shape(requests, count, targets):
    unique = {e.get('messageId'): e for e in requests}
    semantic_keys = ('phase', 'correlationId', 'targetServiceId', 'parentInvocationId',
                     'childInvocationId', 'authorizationMatchesExpected', 'authorizationAbsentFromPayload')
    consistent = all(all(e.get(k) == unique[e.get('messageId')].get(k) for k in semantic_keys)
                     for e in requests)
    expected = {'DIRECT': 1} if count == 1 else {'AUTH': count, 'EXEC': count}
    actual = {}
    for e in unique.values():
        phase = e.get('phase') or 'MISSING'
        actual[phase] = actual.get(phase, 0) + 1
    shape = bool(unique) and all(unique) and actual == expected and consistent
    for phase, n in expected.items():
        group = [e for e in unique.values() if e.get('phase') == phase]
        shape &= (len({e.get('correlationId') for e in group if e.get('correlationId')}) == n
                  and {e.get('targetServiceId') for e in group} == set(targets))
    return bool(shape), actual, list(unique.values())


def related_rpc(events, identifiers):
    def matching(event):
        values = event.get('correlation', {}).values()
        return any(isinstance(value, str) and value in identifiers for value in values)
    return [e for e in events if matching(e)]


def complete_dispatch_checks(events, rpc, parent, targets, children):
    """Feature A4/A19: inspect the entire owned interval, including bad correlations.

    Retransmissions of the same logical message are allowed. They must retain
    its metadata; an extra message cannot disappear through a parent-ID filter.
    This observes dispatch, not the separate durable-admission requirement.
    """
    requests = [e for e in events if e['topic'].endswith('_req')]
    shape, _, unique = phase_shape(requests, len(targets), targets)
    child_map = {c.get('targetAgentId'): c.get('childInvocationId') for c in children}
    exact_children = (len(children) == len(targets) and set(child_map) == set(targets)
                      and all(child_map.values()) and len(set(child_map.values())) == len(targets))
    execs = {e.get('correlationId'): e for e in unique if e.get('phase') == 'EXEC'}
    deliveries = [e for e in events if e['topic'].endswith('_deliver')]
    permissions = [e for e in rpc['relay'] if e['path'].endswith('/invocations:check')]
    return {
        'wholeIntervalHasOnlyOriginalDispatch': shape and bool(parent) and exact_children
            and all(e.get('parentInvocationId') == parent
                    and e.get('childInvocationId') == child_map.get(e.get('targetServiceId'))
                    for e in requests),
        'noCallerPermissionQuery': not any(e['path'].endswith('/invocations:check')
                                         for e in rpc['caller']),
        'exactRelayPermissionCount': len(permissions) == len(targets),
        'onlyOriginalExecDelivered': len(execs) == len(targets) and bool(deliveries)
            and all(e.get('correlationId') in execs
                    and e.get('parentInvocationId') == parent
                    and e.get('childInvocationId') == execs[e['correlationId']].get('childInvocationId')
                    and e.get('targetServiceId') == execs[e['correlationId']].get('targetServiceId')
                    for e in deliveries)
            and set(e.get('correlationId') for e in deliveries) == set(execs),
    }


def query_invariants(snapshot, parent, targets):
    """Feature A3/A15: preserve original members and never call unfinished work success."""
    children = snapshot.get('childResults') or []
    if snapshot.get('parentInvocationId') != parent:
        return False
    if [child.get('targetAgentId') for child in children] != targets:
        return False
    child_ids = [child.get('childInvocationId') for child in children]
    if not all(child_ids) or len(set(child_ids)) != len(targets):
        return False
    states = [child.get('runtimeState') for child in children]
    terminal = {'COMPLETED', 'FAILED', 'REJECTED', 'CANCELED'}
    if snapshot.get('lifecycle') == 'SETTLED' and not all(state in terminal for state in states):
        return False
    if snapshot.get('outcome') == 'ALL_SUCCEEDED' and any(state != 'COMPLETED' for state in states):
        return False
    if snapshot.get('lifecycle') == 'SETTLED' and snapshot.get('outcome') == 'NO_SUCCESS' and any(
            state not in terminal - {'COMPLETED'} for state in states):
        return False
    if snapshot.get('lifecycle') == 'SETTLED' and snapshot.get('outcome') == 'PARTIAL_FAILURE' and (
            not all(state in terminal for state in states)
            or 'COMPLETED' not in states or all(state == 'COMPLETED' for state in states)):
        return False
    return True


def broker_task_witnesses(events, parent, targets):
    """Bind original request identities to real leaf responses, never repair query data.

    Relay rewrites response sourceServiceId. Require the original leaf resp_in
    and exact request correlation; use resp_out only to corroborate that pair.
    Missing responses return a partial witness. Conflicting identities fail closed.
    """
    requests = {}
    for event in events:
        if not (event.get('topic', '').endswith('_req')
                and event.get('parentInvocationId') == parent
                and event.get('phase') in {'EXEC', 'DIRECT'}):
            continue
        target, child, correlation = (event.get(k) for k in
            ('targetServiceId', 'childInvocationId', 'correlationId'))
        if target not in targets or not child or not correlation:
            raise ValueError('Original request identity incomplete')
        identity = (target, child)
        if correlation in requests and requests[correlation] != identity:
            raise ValueError('Conflicting request correlation')
        requests[correlation] = identity
    rows = {}
    for correlation, (target, child) in requests.items():
        responses = [e for e in events if e.get('correlationId') == correlation
            and e.get('topic', '').endswith('_resp_in')
            and e.get('sourceServiceId') == target and e.get('taskId')]
        task_ids = {e['taskId'] for e in responses}
        refs = {e['streamRef'] for e in responses if e.get('streamRef')}
        if len(task_ids) > 1 or len(refs) > 1:
            raise ValueError('Conflicting actual Task/reference')
        if not task_ids:
            continue
        task = next(iter(task_ids))
        for event in events:
            if (event.get('correlationId') == correlation
                    and event.get('topic', '').endswith('_resp_out') and event.get('taskId')):
                if event['taskId'] != task or (event.get('streamRef') and event['streamRef'] not in refs):
                    raise ValueError('Relay changed actual Task/reference')
        row = {'targetAgentId': target, 'childInvocationId': child,
               'runtimeTaskId': task, 'correlationId': correlation,
               'streamRef': next(iter(refs), None)}
        original = [e for e in events if e.get('topic','').endswith('_req')
                    and e.get('parentInvocationId') == parent and e.get('correlationId') == correlation
                    and e.get('phase') in {'EXEC','DIRECT'}]
        for field in ('contextId','traceId'):
            values = {e[field] for e in original if e.get(field)}
            if len(values) > 1:
                raise ValueError('Conflicting original request context')
            row[field] = next(iter(values), None)
        if target in rows and rows[target] != row:
            raise ValueError('Multiple original Tasks for target')
        rows[target] = row
    if len({r['childInvocationId'] for r in rows.values()}) != len(rows):
        raise ValueError('Shared child identity across targets')
    return [rows[target] for target in targets if target in rows]


def running_task_witnesses(s, events, parent, targets):
    """Locate non-streaming Tasks from public runtime diagnostics, validate via GetTask.

    Non-streaming ACCEPTED may arrive only after the held business completes.
    Exact original context plus leaf and child is required; no store reads.
    """
    from pathlib import Path
    rows = {r['targetAgentId']:r for r in broker_task_witnesses(events,parent,targets)}
    roles = {'travel-trip':'trip','travel-hotel':'hotel','travel-hotel-alt':'hotel-alt'}
    for target in targets:
        requests = [e for e in events if e.get('topic','').endswith('_req')
            and e.get('parentInvocationId') == parent and e.get('targetServiceId') == target
            and e.get('phase') in {'EXEC','DIRECT'}]
        identities = {(e.get('childInvocationId'),e.get('correlationId'),e.get('contextId'),e.get('traceId'))
                      for e in requests}
        if not identities:
            continue
        if len(identities) != 1:
            raise ValueError('Conflicting original running request identity')
        child,corr,context,trace = next(iter(identities))
        if not child or not corr or not context or target not in roles:
            raise ValueError('Exact running Task context unavailable')
        task_ids = set()
        path = Path(s.ROOT)/'.run'/(roles[target]+'.log')
        for line in path.read_text(errors='replace').splitlines():
            found = re.search(r'task_admitted taskId=([^ ]+) conversationId=([^ ]+)',line)
            if found and found[2] == context:
                task_ids.add(found[1])
        if len(task_ids) > 1:
            raise ValueError('Multiple actual Tasks for original leaf/context')
        if not task_ids:
            continue
        task = next(iter(task_ids))
        if target in rows:
            if rows[target]['runtimeTaskId'] != task:
                raise ValueError('Broker/runtime Task identity mismatch')
        else:
            rows[target] = {'targetAgentId':target,'childInvocationId':child,'correlationId':corr,
                'runtimeTaskId':task,'contextId':context,'traceId':trace,
                'witnessSource':'RUNTIME_TASK_ADMITTED_DIAGNOSTIC'}
    return [rows[t] for t in targets if t in rows]


def task_headers(headers, context=None, trace=None, target=None):
    """Encode the published unsigned context shape; real RDC still verifies identity.

    Bound expiry comes from issuer introspection, never unverified JWT decoding.
    This is an observer HTTP context, not a synthetic authorization decision.
    """
    import base64
    from identity_controls import introspect
    result = dict(headers)
    if result.get('x-trusted-context'):
        return result
    if os.environ.get('RDC_TRUSTED_CONTEXT'):
        result['x-trusted-context'] = os.environ['RDC_TRUSTED_CONTEXT']
        return result
    token = result['x-origin-authorization']
    identity = introspect(token)
    if (identity.get('active') is not True or identity.get('sub') != result.get('x-user-id')
            or not isinstance(identity.get('exp'), int) or identity['exp'] <= time.time()):
        raise ValueError('Issuer did not confirm observer identity')
    claims = {'originalUserId': identity['sub'], 'tenantId': os.environ.get('AGENT_BUS_TENANT','feat096'),
              'conversationId': context, 'traceId': trace or uuid.uuid4().hex,
              'authorizationRef': None, 'callerAgentId': 'travel-mainplan', 'expiresAt': identity['exp']}
    if target:
        claims['targetAgentId'] = target
    encoded = base64.urlsafe_b64encode(json.dumps(claims,separators=(',',':')).encode()).decode().rstrip('=')+'.none'
    register_secret(encoded)
    result['x-trusted-context'] = encoded
    return result


def task_evidence(s, v, children, headers):
    """Fetch actual leaf Tasks through the existing public A2A GetTask operation."""
    tasks = []
    for child in children:
        target, task_id = child.get('targetAgentId'), child.get('runtimeTaskId')
        if target not in s.PORTS or not task_id:
            raise ValueError('No externally queryable task reference for child')
        request_headers = task_headers(headers, child.get('contextId'), child.get('traceId'), target)
        status, response = v.request(f'http://127.0.0.1:{s.PORTS[target]}/a2a', {
            'jsonrpc': '2.0', 'id': str(uuid.uuid4()), 'method': 'GetTask',
            'params': {'id': task_id, 'tenant': os.environ.get('AGENT_BUS_TENANT', 'feat096')}},
            request_headers)
        if status != 200 or response.get('error') or not isinstance(response.get('result'), dict):
            raise ValueError('Public GetTask observation unavailable; cannot validate aggregation')
        task = response['result']
        tasks.append({'target': target, 'childInvocationId': child['childInvocationId'],
                      'requestedTaskId': task_id, 'task': task})
    return tasks


def completed_task_associations(children, tasks, targets):
    """A3/A15: each ordered child must identify a different, actually completed Task.

    The requirement does not define a resultRef encoding. Use the documented
    task identity and public GetTask result rather than guessing artifact URLs.
    """
    if len(children) != len(targets) or len(tasks) != len(targets):
        return False
    if [child.get('targetAgentId') for child in children] != targets:
        return False
    identifiers = [(item.get('target'), item.get('requestedTaskId')) for item in tasks]
    if len(set(identifiers)) != len(targets):
        return False
    return all(child.get('runtimeTaskId')
               and child.get('childInvocationId')
               and child.get('runtimeState') == 'COMPLETED'
               and item.get('target') == child.get('targetAgentId')
               and item.get('childInvocationId') == child.get('childInvocationId')
               and item.get('requestedTaskId') == child.get('runtimeTaskId')
               and item.get('task', {}).get('id') == child.get('runtimeTaskId')
               and item.get('task', {}).get('status', {}).get('state') == 'TASK_STATE_COMPLETED'
               for child, item in zip(children, tasks))


_additional_secrets = set()


def register_secret(value):
    """Remember external binding credentials only in this short-lived probe process."""
    if value:
        _additional_secrets.add(value)
        _additional_secrets.add(value.removeprefix('Bearer '))


def save_safe(output, evidence, token):
    text = json.dumps(evidence, ensure_ascii=False, indent=2)
    # Even error/result fields from the SUT must not leak real credentials.
    secrets = [token, token.removeprefix('Bearer '), *_additional_secrets]
    for key in ('LLM_API_KEY', 'RDC_USER_AUTHORIZATION', 'FEAT096_INVALID_AUTHORIZATION',
                'FEAT096_EXPIRED_AUTHORIZATION', 'FEAT096_OTHER_AUTHORIZATION',
                'RDC_IAM_CLIENT_SECRET', 'RDC_REGISTRY_TOKEN', 'RDC_TRUSTED_CONTEXT', 'RDC_ADMIN_AUTHORIZATION'):
        value = os.environ.get(key, '')
        secrets.extend([value, value.removeprefix('Bearer ')])
    for secret in secrets:
        if secret:
            text = text.replace(secret, '[REDACTED]')
    text = re.sub(r'Bearer\s+[^\s"\\]+', 'Bearer [REDACTED]', text, flags=re.IGNORECASE)
    output.write_text(text, encoding='utf-8')


def run_journey(s, v, case, output):
    count, single, mode = CASES[case]
    # Transport equality does not require an allow verdict or a real issued identity.
    v.IDENTITY_MODE = 'unissued' if mode == 'relay-token' else 'real'
    headers = v.identity_headers()  # Missing precondition raises ERROR, never a false negative PASS.
    if mode in {'AUTH_INVALID', 'AUTH_EXPIRED'}:
        var = 'FEAT096_INVALID_AUTHORIZATION' if mode == 'AUTH_INVALID' else 'FEAT096_EXPIRED_AUTHORIZATION'
        supplied = os.environ.get(var, '')
        if not supplied.startswith('Bearer ') or not supplied[7:].strip():
            raise ValueError('Real negative credential required in ' + var)
        headers = dict(headers, **{'x-origin-authorization': supplied})
    token = headers['x-origin-authorization']
    previous_expected = os.environ.get('FEAT096_EXPECTED_AUTHORIZATION')
    os.environ['FEAT096_EXPECTED_AUTHORIZATION'] = token
    targets = s.TARGETS[:count]
    context = 'feat096-' + str(uuid.uuid4())
    configured = []
    evidence = {'case': case, 'scope': mode, 'identityMode': v.IDENTITY_MODE, 'passed': False}
    try:
        for port in (18097, 18098):
            url = f'http://127.0.0.1:{port}/_demo/expected-authorization'
            status, control = v.request(url, {}, headers)
            if status != 200 or control.get('configured') is not True:
                raise ValueError('RDC observer could not install in-memory comparison')
            configured.append(url)
        start = s.broker('checkpoint')
        before, rpc_before = v.execution_counts(), v.rdc_observations()
        if mode == 'success' and count >= 2:
            if (set(before) != set(s.TARGETS) or any(c.get('waiting') or c.get('controlId')
                    or c.get('delayMillis') or c.get('failExecution') for c in before.values())
                    or any(row.get('transportFault') or row.get('responseGate') or row.get('heldResponses')
                           for row in rpc_before.values())):
                raise ValueError('Idle owned interval with no injected faults required')
        body = {'input': v.INPUT + '\n请求标识：' + context
                + '\n正文对照字段（不作为身份）：Bearer feat096-payload-canary',
                'contextId': context, 'stream': False}
        if single:
            body['agentId'] = targets[0]
        else:
            body.update(targets=[{'agentId': t} for t in targets],
                        timeoutMillis=240000 if case in {'flowBatchTwo', 'stateAllSucceeded'} else 120000)
        status, submission = v.request('http://127.0.0.1:18191/demo/' + ('single' if single else 'batches'), body, headers)
        evidence.update(httpStatus=status, submission=submission)
        if status != 202:
            save_safe(output, evidence, token)
            return
        parent = submission.get('parentInvocationId')
        observation_id = submission.get('observationId')
        deadline = time.monotonic() + (260 if case in {'flowBatchTwo', 'stateAllSucceeded'} else 140)
        observation, query, query_status = {}, {}, None
        query_snapshots = []
        while time.monotonic() < deadline:
            _, observation = v.request('http://127.0.0.1:18191' + submission['observationUrl'])
            if parent:
                query_status, query = v.request('http://127.0.0.1:18191/demo/batches/' + parent)
                if query_status == 200 and (not query_snapshots or query_snapshots[-1]['query'] != query):
                    query_snapshots.append({'observedMillis': int(time.time() * 1000), 'query': query})
            # Future completion may precede the durable query projection. For the
            # aggregation case keep polling its actual Oracle within the same bound.
            aggregate_ready = (query.get('lifecycle') == 'SETTLED'
                               and query.get('outcome') == 'ALL_SUCCEEDED')
            if observation.get('finished') and (mode != 'all-succeeded'
                    or observation.get('failure') or aggregate_ready):
                break
            time.sleep(.25)
        scan = s.broker('scan', checkpoint=start)
        if scan.get('complete') is not True:
            raise ValueError('Incomplete Broker observation window')
        events = scan['events']
        requests = checked_requests(events, parent, observation_id, context)
        shape, counts, unique = phase_shape(requests, count, targets)
        ids = {x for x in [parent, observation_id, context] if x}
        ids.update(e['correlationId'] for e in unique if e.get('correlationId'))
        deliveries = [e for e in events if e['topic'].endswith('_deliver')
                      and e.get('correlationId') in ids]
        ids.update(e['contextId'] for e in deliveries if e.get('contextId'))
        rpc = v.rdc_delta(rpc_before, v.rdc_observations())
        auth_requests = [e for e in unique if e.get('phase') in ('AUTH', 'DIRECT')]
        request_ids = {e.get('correlationId') for e in auth_requests if e.get('correlationId')}
        rpc_ids = request_ids | {e.get('messageId') for e in auth_requests if e.get('messageId')}
        relay = [e for e in rpc['relay'] if e['path'].endswith('/invocations:check')
                 and (e.get('correlation', {}).get('requestId') in rpc_ids
                      or e.get('correlation', {}).get('conversationId') in ids)]
        callee = related_rpc([e for e in rpc['callee'] if e['path'].endswith('/identities:verify')], ids)
        after = v.execution_counts()
        if any(before[t]['processId'] != after[t]['processId'] for t in before):
            raise ValueError('Business counter process changed during observation')
        invoked = {t: after[t]['invoked'] - before[t]['invoked'] for t in before}
        failures = {t: after[t]['injectedFailures'] - before[t]['injectedFailures'] for t in before}
        result = observation.get('result') or {}
        children = query.get('childResults') or []
        query_success = (query_status == 200 and query.get('parentInvocationId') == parent
                         and query.get('lifecycle') == 'SETTLED' and query.get('outcome') == 'ALL_SUCCEEDED'
                         and [c.get('targetAgentId') for c in children] == targets
                         and len({c.get('childInvocationId') for c in children if c.get('childInvocationId')}) == count
                         and all(c.get('runtimeState') == 'COMPLETED' and c.get('runtimeTaskId') for c in children))
        single_success = (result.get('remoteState') == 'TASK_STATE_COMPLETED'
                          and bool(result.get('remoteTaskId')) and result.get('result') is not None)
        relay_targets = all(sum((e.get('correlation', {}).get('requestId') in
                                {request.get('correlationId'), request.get('messageId')}
                                or e.get('correlation', {}).get('conversationId') in ids)
                            and e.get('correlation', {}).get('targetAgentIds') == [request.get('targetServiceId')]
                            for e in relay) == 1 for request in auth_requests)
        relay_success = (len(relay) == count and relay_targets and all(e.get('httpStatus') == 200
                         and e.get('allAllowed') is True and not e.get('transportError')
                         and len(e.get('results', [])) == 1
                         and e['results'][0].get('allowed') is True
                         and e['results'][0].get('agentId') == e['correlation']['targetAgentIds'][0]
                         for e in relay))
        # Match observed calls to this invocation, not to a coincidental background RPC.
        identity_success = (len(callee) == count and all(e.get('httpStatus') == 200
                            and e.get('authorizationMatchesExpected') is True
                            and e.get('identityResult') == 'OK' and e.get('roleQueryResult') == 'OK' for e in callee)
                            and {e.get('correlation', {}).get('agentId') for e in callee} == set(targets))
        execs = [e for e in unique if e.get('phase') == 'EXEC']
        verdicts = [e for e in events if e.get('eventType') == 'A2A_AUTH_VERDICT'
                    and e.get('correlationId') in request_ids]
        allowed_verdicts = (bool(request_ids) and all(
            any(e.get('correlationId') == cid for e in verdicts) for cid in request_ids)
            and all(e.get('allowed') is True for e in verdicts))
        ordered_allow = (count == 1 or (len(execs) == count and relay_success
                         and allowed_verdicts
                         and max(e['completedMillis'] for e in relay) <= min(e['storeTimestamp'] for e in execs)
                         and all(min(e['storeTimestamp'] for e in verdicts if e.get('correlationId') == cid)
                                 <= min(e['storeTimestamp'] for e in execs) for cid in request_ids)))
        token_wire = bool(unique) and all(e.get('authorizationMatchesExpected') is True
                                        and e.get('authorizationAbsentFromPayload') is True for e in unique)
        execution_exact = all(invoked[t] == (1 if t in targets else 0) and failures[t] == 0 for t in before)
        checks = {'phaseShape': shape, 'relayAllow': relay_success, 'receiverIdentity': identity_success,
                  'execAfterAllAllow': ordered_allow, 'tokenWire': token_wire,
                  'actualBusinessInvocations': execution_exact,
                  'productResult': single_success if single else query_success,
                  'finishedWithoutFailure': observation.get('finished') is True and not observation.get('failure')}
        if mode == 'success' and count >= 2:
            checks.update(complete_dispatch_checks(events, rpc, parent, targets, children))
            evidence['wholeIntervalRdcCalls'] = rpc
        if mode == 'relay-token':
            auths = [e for e in unique if e.get('phase') == 'AUTH']
            checks = {'threeAuth': len(auths) == count and len(request_ids) == count
                      and {e.get('targetServiceId') for e in auths} == set(targets),
                      'originalTokenAtBroker': bool(auths) and all(e.get('authorizationMatchesExpected') is True
                                               and e.get('authorizationAbsentFromPayload') is True for e in auths),
                      'perTargetRpc': relay_targets and len(relay) == count,
                      'originalTokenAtRdc': len(relay) == count and all(e.get('authorizationMatchesExpected') is True for e in relay),
                      'realRdcReached': len(relay) == count and all(not e.get('transportError') for e in relay)}
        elif mode in {'AUTH_INVALID', 'AUTH_EXPIRED'}:
            responses = [e for e in events if e.get('correlationId') in ids and e.get('allowed') is False]
            checks = {'originalAuthTransport': len(unique) == count and all(e.get('phase') == 'AUTH' for e in unique) and token_wire,
                      'realRdcReason': bool(relay) and all(e.get('httpStatus') == 401 and e.get('code') == mode for e in relay),
                      'callerReason': (observation.get('failure') or {}).get('code') == mode,
                      'noExec': not execs and not any(e.get('phase') == 'DIRECT' for e in unique),
                      'noBusiness': all(n == 0 for n in invoked.values()) and all(n == 0 for n in failures.values()),
                      'noDelivery': not any(e['topic'].endswith('_deliver') and e.get('correlationId') in ids for e in events),
                      'actualDeniedVerdict': bool(responses) and all(e.get('code') == mode for e in responses)}
        elif mode == 'exec-token':
            checks = {'realAuthAllowed': relay_success, 'phaseAndTargetShape': shape, 'execCount': len(execs) == count,
                      'tokenAtExec': len(execs) == count and all(e.get('authorizationMatchesExpected') is True
                                      and e.get('authorizationAbsentFromPayload') is True for e in execs),
                      'tokenAtDelivery': len(deliveries) >= count and all(e.get('authorizationMatchesExpected') is True
                                          and e.get('authorizationAbsentFromPayload') is True for e in deliveries),
                      'deliveryAssociation': all(any(d.get('correlationId') == e.get('correlationId')
                          and d.get('parentInvocationId') == parent
                          and e.get('childInvocationId')
                          and d.get('childInvocationId') == e.get('childInvocationId')
                          and d.get('targetServiceId') == e.get('targetServiceId') for d in deliveries) for e in execs),
                      'tokenAtReceiver': identity_success}
        elif mode == 'correlation':
            auths = {e.get('targetServiceId'): e for e in unique if e.get('phase') == 'AUTH'}
            execution = {e.get('targetServiceId'): e for e in execs}
            checks = {'shape': shape, 'stableChildren': all(t in auths and t in execution
                      and auths[t].get('childInvocationId') and auths[t].get('childInvocationId') == execution[t].get('childInvocationId')
                      and auths[t].get('parentInvocationId') == parent == execution[t].get('parentInvocationId') for t in targets),
                      'verdictCorrelation': allowed_verdicts,
                      'resultChildren': all(any(c.get('targetAgentId') == t
                          and c.get('childInvocationId') == auths[t].get('childInvocationId') for c in children)
                          for t in targets if t in auths) and len(auths) == count,
                      'realResult': query_success}
        elif mode in {'query-child', 'all-succeeded'}:
            checks = {'realBusinessCompleted': query_success and execution_exact,
                      'snapshotsRetainMembersAndTruth': bool(query_snapshots) and all(
                          query_invariants(item['query'], parent, targets) for item in query_snapshots),
                      'finishedWithoutFailure': observation.get('finished') is True and not observation.get('failure')}
            if query_success:
                if mode == 'query-child':
                    child_queries = []
                    for child in children:
                        child_status, child_query = v.request('http://127.0.0.1:18191/demo/batches/' + parent
                            + '?' + urlencode({'childInvocationId': child['childInvocationId']}))
                        child_queries.append({'requestedChild': child['childInvocationId'],
                                              'httpStatus': child_status, 'query': child_query})
                    checks['onlyRequestedChildReturned'] = all(item['httpStatus'] == 200
                        and item['query'].get('parentInvocationId') == parent
                        and item['query'].get('childResults') == [child]
                        for item, child in zip(child_queries, children))
                    evidence['childQueries'] = child_queries
                else:
                    tasks = task_evidence(s, v, children, headers)
                    checks['actualCompletedTaskAssociations'] = completed_task_associations(children, tasks, targets)
                    first = query_snapshots[0]['query']['childResults'] if query_snapshots else []
                    associations = {c.get('targetAgentId'): c.get('childInvocationId') for c in first}
                    checks['stableChildrenThroughCompletion'] = len(associations) == count and all(
                        associations.get(c.get('targetAgentId')) == c.get('childInvocationId')
                        for snapshot in query_snapshots for c in snapshot['query']['childResults'])
                    evidence['actualTasks'] = tasks
            else:
                checks['requiredFinalStateReached'] = False
        evidence.update(checks=checks, passed=all(checks.values()), phaseCounts=counts, events=events,
                        observation=observation, productQuery=query, rdcCalls={'relay': relay, 'callee': callee},
                        uncorrelatedRdcCalls={'relay': len(rpc['relay']) - len(relay), 'callee': len(rpc['callee']) - len(callee)},
                        invocationDelta=invoked, querySnapshots=query_snapshots)
        save_safe(output, evidence, token)
    except Exception as error:
        # Record partial observations before classifying fixture/precondition errors.
        # Raw exception messages may contain credentials or response bodies.
        evidence.update(passed=False, fixtureErrorType=type(error).__name__,
                        fixtureError='Observation/precondition failed; see retained sanitized evidence')
        save_safe(output, evidence, token)
        raise
    finally:
        cleanup_errors = []
        for url in configured:
            try:
                status, control = v.request(url, {})  # Clear expected secret from observer memory.
                if status != 200 or control.get('configured') is not False:
                    cleanup_errors.append(url)
            except (OSError, ValueError):
                cleanup_errors.append(url)
        if previous_expected is None:
            os.environ.pop('FEAT096_EXPECTED_AUTHORIZATION', None)
        else:
            os.environ['FEAT096_EXPECTED_AUTHORIZATION'] = previous_expected
        if cleanup_errors:
            evidence.update(passed=False, fixtureError='Observer token cleanup failed; stop the owned observer processes',
                            cleanupErrors=cleanup_errors)
            save_safe(output, evidence, token)
            raise RuntimeError('RDC observer cleanup failed; evidence contains endpoint names only')
