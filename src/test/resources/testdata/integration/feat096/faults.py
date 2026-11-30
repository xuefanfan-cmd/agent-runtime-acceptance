"""FEAT096 A9/A10/A21: real connection loss/silence; no synthetic authorization responses."""
import os
import time
import uuid

from journey import checked_requests, save_safe

CASES = {'authRdcDown': 'disconnect', 'authRdcTimeout': 'silence'}


def fault_checks(events, hits, observation, query_status, query, before, after, calls,
                 parent, targets, mode):
    """A10: inspect the complete owned interval, including corrupted correlations."""
    requests = [e for e in events if e['topic'].endswith('_req')]
    unique = {e.get('messageId'): e for e in requests}
    auth_ids = {e.get('correlationId') for e in requests if e.get('correlationId')}
    verdicts = [e for e in events if e.get('eventType') == 'A2A_AUTH_VERDICT'
                and e.get('correlationId') in auth_ids]
    fields = ('phase', 'correlationId', 'parentInvocationId', 'childInvocationId',
              'targetServiceId', 'authorizationMatchesExpected')
    return {
        'actualFaultHitThisCall': bool(hits) and all(e.get('faultMode') == mode
            and e.get('upstreamContacted') is False for e in hits),
        'originalTokenReachedFaultBoundary': bool(hits) and all(
            e.get('authorizationMatchesExpected') is True for e in hits),
        # Failure may abort unsent AUTH; require only valid original members,
        # never invent a requirement to finish all N sends after an error.
        'originalAuthRequestsOnly': bool(unique) and all(unique) and len(unique) <= len(targets)
            and all(e.get('phase') == 'AUTH' and e.get('parentInvocationId') == parent
                    and e.get('targetServiceId') in targets and e.get('correlationId')
                    and e.get('childInvocationId') and e.get('authorizationMatchesExpected') is True
                    and e.get('authorizationAbsentFromPayload') is True for e in requests)
            and len(auth_ids) == len(unique)
            and len({e.get('targetServiceId') for e in unique.values()}) == len(unique)
            and all(all(e.get(key) == unique[e.get('messageId')].get(key) for key in fields)
                    for e in requests),
        'explicitDependencyFailure': observation.get('finished') is True
            and (observation.get('failure') or {}).get('code') == 'RDC_UNAVAILABLE',
        'realRelayErrorVerdict': bool(verdicts) and all(e.get('allowed') is False
            and e.get('code') == 'RDC_UNAVAILABLE' for e in verdicts),
        'zeroDeliveryAcrossEntireInterval': not any(e['topic'].endswith('_deliver') for e in events),
        'zeroBusinessInvocations': set(before) == set(after) == set(targets) and all(
            before[t]['processId'] == after[t]['processId']
            and before[t]['invoked'] == after[t]['invoked']
            and before[t]['injectedFailures'] == after[t]['injectedFailures'] for t in targets),
        'noSuccessfulAdmission': query_status == 404 or (query_status == 200
            and query.get('parentInvocationId') == parent
            and query.get('lifecycle') not in {'ADMITTED', 'DISPATCHING', 'ACTIVE'}
            and query.get('outcome') not in {'ALL_SUCCEEDED', 'PARTIAL_FAILURE'}
            and not any(c.get('runtimeTaskId') for c in query.get('childResults', []))),
        'callerDoesNotCheckPermission': not any(e['path'].endswith('/invocations:check') for e in calls['caller']),
    }


def run_fault(s, v, case, output):
    v.IDENTITY_MODE = 'real'
    headers = v.identity_headers()
    token = headers['x-origin-authorization']
    identifier = 'rdc-fault-' + str(uuid.uuid4())
    mode = CASES[case]
    observer = 'http://127.0.0.1:18097'
    evidence = {'case': case, 'passed': False, 'faultMode': mode, 'baseline': []}
    configured = False
    previous = os.environ.get('FEAT096_EXPECTED_AUTHORIZATION')
    os.environ['FEAT096_EXPECTED_AUTHORIZATION'] = token
    try:
        current = v.rdc_observations()
        if current['relay'].get('transportFault') or current['relay'].get('heldResponses') or current['relay'].get('responseGate'):
            raise ValueError('Previous RDC transport control remains active')
        # A genuine per-target allow baseline rules out an unrelated identity/permission failure.
        # These direct calls are setup evidence and excluded from Bus RPC counts.
        for target in s.TARGETS:
            status, decision = v.request(observer + '/v2/authorization/invocations:check', {
                'requestId': identifier + '-' + target, 'callerAgentId': 'travel-mainplan',
                'targetAgentIds': [target], 'conversationId': identifier, 'operation': 'SendMessage'},
                {**headers, 'X-Tenant-ID': os.environ.get('AGENT_BUS_TENANT', 'feat096')})
            allowed = (status == 200 and decision.get('allAllowed') is True
                       and len(decision.get('results', [])) == 1
                       and decision['results'][0].get('agentId') == target
                       and decision['results'][0].get('allowed') is True
                       and decision['results'][0].get('code') != 'BYPASSED')
            evidence['baseline'].append({'target': target, 'httpStatus': status, 'actualAllow': allowed})
            if not allowed:
                save_safe(output, evidence, token)
                raise ValueError('Real RDC allow baseline unavailable; network-fault case not entered')
        before, rpc_before = v.execution_counts(), v.rdc_observations()
        if set(before) != set(s.TARGETS):
            raise ValueError('All three business execution observers required')
        checkpoint = s.broker('checkpoint')
        status, _ = v.request(observer + '/_demo/expected-authorization', {}, headers)
        if status != 200:
            raise ValueError('Token equality observation unavailable')
        configured = True
        status, _ = v.request(observer + '/_demo/transport-fault', {'id': identifier, 'mode': mode})
        if status != 200:
            raise ValueError('Could not arm real connection fault')
        fault = v.rdc_observations()['relay'].get('transportFault', {})
        if fault.get('id') != identifier or fault.get('mode') != mode or fault.get('expiresAt', 0) - time.time() < 35:
            raise ValueError('Owned fault lease could not be verified')
        started = time.monotonic()
        status, submission = v.request('http://127.0.0.1:18191/demo/batches', {
            'targets': [{'agentId': t} for t in s.TARGETS], 'input': v.INPUT,
            'contextId': identifier, 'stream': False, 'timeoutMillis': 60000}, headers)
        evidence.update(httpStatus=status, submission=submission)
        if status != 202:
            save_safe(output, evidence, token)
            return
        parent = submission['parentInvocationId']
        observation = {}
        # 25 seconds is a test watchdog, not a new product SLA. It is below the
        # 45-second silence lease and 60-second batch deadline, so a lease release
        # or batch expiration cannot masquerade as the Relay dependency timeout.
        deadline = started + 25
        while time.monotonic() < deadline:
            _, observation = v.request('http://127.0.0.1:18191' + submission['observationUrl'])
            # Include a minimum complete 12-second interval after an early error
            # to catch unintended dispatch; this is not a product SLA.
            if observation.get('finished') and time.monotonic() - started >= 12:
                break
            time.sleep(.2)
        observed_elapsed = time.monotonic() - started
        query_status, query = v.request('http://127.0.0.1:18191/demo/batches/' + parent)
        scan = s.broker('scan', checkpoint=checkpoint)
        if scan.get('complete') is not True:
            raise ValueError('Broker scan incomplete')
        events = scan['events']
        requests = checked_requests(events, parent, None, identifier)
        correlations = {e.get('correlationId') for e in requests if e.get('correlationId')}
        message_ids = {e.get('messageId') for e in requests if e.get('messageId')}
        current = v.rdc_observations()
        calls = v.rdc_delta(rpc_before, current)
        hits = [e for e in calls['relay'] if e.get('faultId') == identifier
                and (e.get('correlation', {}).get('requestId') in correlations | message_ids
                     or e.get('correlation', {}).get('conversationId') in {identifier, parent} | correlations | message_ids)]
        after = v.execution_counts()
        checks = fault_checks(events, hits, observation, query_status, query, before, after, calls,
                              parent, list(s.TARGETS), mode)
        evidence.update(checks=checks, passed=all(checks.values()), observation=observation,
                        elapsedSeconds=observed_elapsed, queryStatus=query_status, productQuery=query,
                        events=events, rdcCalls=calls, faultHits=hits,
                        executionBefore=before, executionAfter=after)
        if not hits:
            raise ValueError('Required network fault did not hit the original call')
        if (time.time() >= fault['expiresAt']
                or current['relay'].get('transportFault', {}).get('id') != identifier):
            raise ValueError('Fault expired before complete evidence was collected')
        if not observation.get('finished'):
            raise ValueError('Dependency result not observed before fixture watchdog')
        if any(before[t]['processId'] != after[t]['processId'] for t in before):
            raise ValueError('Execution observer process changed')
        save_safe(output, evidence, token)
    except Exception as error:
        # Record partial observations before classifying fixture/precondition errors.
        # Raw exception messages may contain credentials or response bodies.
        evidence.update(passed=False, fixtureErrorType=type(error).__name__,
                        fixtureError='Observation/precondition failed; see retained sanitized evidence')
        save_safe(output, evidence, token)
        raise
    finally:
        errors = []
        if configured:
            for path, body in [('/_demo/transport-fault', {'id': identifier, 'mode': 'clear'}),
                               ('/_demo/expected-authorization', {})]:
                try:
                    status, _ = v.request(observer + path, body)
                    if status != 200:
                        errors.append(path)
                except (OSError, ValueError):
                    errors.append(path)
        if previous is None:
            os.environ.pop('FEAT096_EXPECTED_AUTHORIZATION', None)
        else:
            os.environ['FEAT096_EXPECTED_AUTHORIZATION'] = previous
        if errors:
            evidence.update(passed=False, fixtureError='RDC fault cleanup failed', cleanup=errors)
            save_safe(output, evidence, token)
            raise RuntimeError('Owned RDC observer fault cleanup required')
