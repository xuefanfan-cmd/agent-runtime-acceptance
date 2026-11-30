"""Feature A19/A21: release a real target verdict only after observing the waiting window."""
import os
import time
import uuid

from journey import checked_requests, phase_shape, save_safe


def actual_allow(event, target):
    rows = event.get('results') or []
    return (event.get('httpStatus') == 200 and not event.get('transportError')
            and event.get('allAllowed') is True and len(rows) == 1
            and rows[0].get('agentId') == target and rows[0].get('allowed') is True
            and rows[0].get('code') != 'BYPASSED')


def missing_verdict_checks(events, calls, observation, query_status, query,
                           before, after, parent, targets, gate_id):
    """A9/A21: two actual allow verdicts cannot substitute for the missing third."""
    requests = [e for e in events if e['topic'].endswith('_req')]
    unique = {e.get('messageId'): e for e in requests}
    auths = {e.get('targetServiceId'): e for e in unique.values()}
    permission = [e for e in calls['relay'] if e['path'].endswith('/invocations:check')]
    held = [e for e in permission if e.get('responseGateId') == gate_id]
    delayed = held[0].get('correlation',{}).get('targetAgentIds',[None])[0] if len(held)==1 else None
    verdicts = [e for e in events if e.get('eventType') == 'A2A_AUTH_VERDICT']
    failure = observation.get('failure') or {}
    timeout_times = [e.get('storeTimestamp') for e in verdicts if e.get('allowed') is False
                     and e.get('code') == 'RDC_UNAVAILABLE'
                     and e.get('correlationId') == auths.get(delayed, {}).get('correlationId')
                     and isinstance(e.get('storeTimestamp'), (int, float))]

    def matches(call, target):
        request = auths.get(target, {})
        return (call.get('correlation', {}).get('targetAgentIds') == [target]
                and bool(request.get('correlationId'))
                and any(value in {request.get('messageId'), request.get('correlationId')}
                        for value in (call.get('correlation', {}).get('requestId'),
                                      call.get('correlation', {}).get('conversationId'))))

    return {
        'threeOriginalAuthOnly': len(unique) == 3 and all(unique)
            and set(auths) == set(targets)
            and len({e.get('correlationId') for e in unique.values() if e.get('correlationId')}) == 3
            and all(e.get('phase') == 'AUTH' and e.get('parentInvocationId') == parent
                    and e.get('authorizationMatchesExpected') is True
                    and e.get('authorizationAbsentFromPayload') is True for e in requests),
        'realPerTargetAllowAtRdc': len(permission) == 3 and all(
            sum(matches(e, target) and actual_allow(e, target) for e in permission) == 1
            for target in targets),
        'thirdResponseActuallyStillHeld': len(held) == 1 and matches(held[0], delayed)
            and held[0].get('responseHeld') is True
            and not held[0].get('responseSentMillis') and not held[0].get('responseGateExpired'),
        'otherTwoAllowVerdictsPresent': all(any(e.get('allowed') is True
            and e.get('correlationId') == auths.get(target, {}).get('correlationId')
            for e in verdicts) for target in targets if target != delayed),
        'partialAllowsPrecedeTimeout': bool(timeout_times) and all(any(
            e.get('allowed') is True
            and e.get('correlationId') == auths.get(target, {}).get('correlationId')
            and isinstance(e.get('storeTimestamp'), (int, float))
            and e['storeTimestamp'] < min(timeout_times)
            for e in verdicts) for target in targets if target != delayed),
        'noAllowForHeldTarget': not any(e.get('allowed') is True
            and e.get('correlationId') == auths.get(delayed, {}).get('correlationId') for e in verdicts),
        'explicitDependencyTimeout': observation.get('finished') is True
            and failure.get('type') == 'InvocationAuthorizationException'
            and failure.get('code') == 'RDC_UNAVAILABLE',
        'heldTargetTimeoutVerdict': any(e.get('allowed') is False
            and e.get('code') == 'RDC_UNAVAILABLE'
            and e.get('correlationId') == auths.get(delayed, {}).get('correlationId') for e in verdicts),
        'zeroDelivery': not any(e['topic'].endswith('_deliver') for e in events),
        'zeroBusiness': bool(before) and set(before) == set(after) and all(
            before[t]['processId'] == after[t]['processId']
            and before[t]['invoked'] == after[t]['invoked']
            and before[t]['injectedFailures'] == after[t]['injectedFailures'] for t in before),
        'notAdmittedFromPartialApproval': query_status == 404 or (query_status == 200
            and query.get('lifecycle') not in {'ADMITTED', 'DISPATCHING', 'ACTIVE'}
            and query.get('outcome') not in {'ALL_SUCCEEDED', 'PARTIAL_FAILURE'}
            and not any(c.get('runtimeTaskId') for c in query.get('childResults', []))),
        'noCallerPermissionCheck': not any(e['path'].endswith('/invocations:check')
                                         for e in calls['caller']),
    }


def run_missing_verdict(s, v, output):
    v.IDENTITY_MODE = 'real'
    headers = v.identity_headers()
    token = headers['x-origin-authorization']
    targets = list(s.TARGETS)
    identifier = 'missing-verdict-' + str(uuid.uuid4())
    observer = 'http://127.0.0.1:18097'
    evidence = {'case': 'authMissingVerdict', 'passed': False, 'baseline': []}
    owned = False
    expected_before = os.environ.get('FEAT096_EXPECTED_AUTHORIZATION')
    os.environ['FEAT096_EXPECTED_AUTHORIZATION'] = token

    def control(action):
        status, body = v.request(observer + '/_demo/target-response-gate',
                                {'id': identifier, 'action': action, 'target': 'ordinal:3'})
        if status != 200 or body.get('configured') is not True:
            raise ValueError('Owned response gate unavailable')

    try:
        initial = v.rdc_observations()['relay']
        if initial.get('responseGate') or initial.get('transportFault') or initial.get('heldResponses'):
            raise ValueError('RDC observer must have no other active fault')
        for target in targets:
            status, decision = v.request(observer + '/v2/authorization/invocations:check', {
                'requestId': identifier + '-' + target, 'conversationId': identifier,
                'callerAgentId': 'travel-mainplan', 'targetAgentIds': [target],
                'operation': 'SendMessage'}, headers)
            allowed = actual_allow(dict(decision, httpStatus=status), target)
            evidence['baseline'].append({'target': target, 'httpStatus': status, 'allowed': allowed})
            if not allowed:
                raise ValueError('Actual per-target permission baseline unavailable')
        before, rpc_before = v.execution_counts(), v.rdc_observations()
        checkpoint = s.broker('checkpoint')
        control('hold')
        owned = True
        gate = v.rdc_observations()['relay'].get('responseGate', {})
        if gate.get('id') != identifier or gate.get('expiresAt', 0) - time.time() < 35:
            raise ValueError('Response gate lease insufficient for observation')
        status, submission = v.request('http://127.0.0.1:18191/demo/batches', {
            'targets': [{'agentId': t} for t in targets], 'input': v.INPUT,
            'contextId': identifier, 'stream': False, 'timeoutMillis': 10000}, headers)
        evidence.update(httpStatus=status, submission=submission)
        if status != 202:
            return
        parent = submission['parentInvocationId']
        deadline = time.monotonic() + 12
        observation = {}
        while time.monotonic() < deadline:
            _, observation = v.request('http://127.0.0.1:18191' + submission['observationUrl'])
            time.sleep(.2)
        query_status, query = v.request('http://127.0.0.1:18191/demo/batches/' + parent)
        scan = s.broker('scan', checkpoint=checkpoint)
        if scan.get('complete') is not True:
            raise ValueError('Incomplete Broker observation')
        after, current = v.execution_counts(), v.rdc_observations()
        if time.time() >= gate['expiresAt'] or current['relay'].get('responseGate', {}).get('id') != identifier:
            raise ValueError('Gate expired or changed before observation completed')
        calls = v.rdc_delta(rpc_before, current)
        checks = missing_verdict_checks(scan['events'], calls, observation, query_status, query,
                                        before, after, parent, targets, identifier)
        # No held call or no other actual allows means the required fault window was never entered.
        if not checks['realPerTargetAllowAtRdc'] or not checks['thirdResponseActuallyStillHeld']:
            evidence.update(checks=checks, events=scan['events'], rdcCalls=calls)
            raise ValueError('Required real per-target held-response window not reached')
        evidence.update(checks=checks, passed=all(checks.values()), events=scan['events'],
                        rdcCalls=calls, observation=observation, productQuery=query,
                        queryStatus=query_status, executionBefore=before, executionAfter=after,
                        observationSeconds=12, batchTimeoutMillis=10000)
    except Exception as error:
        evidence.update(passed=False, fixtureErrorType=type(error).__name__,
                        fixtureError='Missing-verdict prerequisite or observation failed')
        raise
    finally:
        try:
            if owned:
                control('release')
        except Exception:
            evidence.update(passed=False, fixtureError='Owned response gate cleanup failed')
            raise
        finally:
            if expected_before is None:
                os.environ.pop('FEAT096_EXPECTED_AUTHORIZATION', None)
            else:
                os.environ['FEAT096_EXPECTED_AUTHORIZATION'] = expected_before
            save_safe(output, evidence, token)


def run_delayed(s, v, output):
    v.IDENTITY_MODE = 'real'
    headers = v.identity_headers()
    token = headers['x-origin-authorization']
    targets = list(s.TARGETS)
    # Submission order is concurrent. Hold the third actual RDC response,
    # after two real responses were forwarded, instead of guessing a leaf.
    delayed_target = None
    identifier = 'verdict-' + str(uuid.uuid4())
    observer = 'http://127.0.0.1:18097'
    evidence = {'case': 'authDelayedVerdict', 'passed': False, 'delayedTarget': delayed_target}
    owned = False
    expected_before = os.environ.get('FEAT096_EXPECTED_AUTHORIZATION')
    os.environ['FEAT096_EXPECTED_AUTHORIZATION'] = token

    def control(action):
        status, body = v.request(observer + '/_demo/target-response-gate',
                                 {'id': identifier, 'action': action, 'target': 'ordinal:3'})
        if status != 200 or body.get('configured') is not True:
            raise ValueError('Owned target response gate unavailable')

    try:
        initial = v.rdc_observations()
        if initial['relay'].get('responseGate') or initial['relay'].get('transportFault'):
            raise ValueError('Another RDC fault is active')
        baseline = []
        for target in targets:
            status, decision = v.request(observer + '/v2/authorization/invocations:check', {
                'requestId': identifier + '-' + target, 'conversationId': identifier,
                'callerAgentId': 'travel-mainplan', 'targetAgentIds': [target],
                'operation': 'SendMessage'}, headers)
            allowed = actual_allow(dict(decision, httpStatus=status), target)
            baseline.append({'target': target, 'httpStatus': status, 'allowed': allowed})
            evidence['baseline'] = baseline
            if not allowed:
                raise ValueError('Real per-target allow baseline unavailable')
        before, rpc_before = v.execution_counts(), v.rdc_observations()
        checkpoint = s.broker('checkpoint')
        control('hold')
        owned = True
        status, submission = v.request('http://127.0.0.1:18191/demo/batches', {
            'targets': [{'agentId': target} for target in targets], 'input': v.INPUT,
            'contextId': identifier, 'stream': False, 'timeoutMillis': 60000}, headers)
        evidence.update(httpStatus=status, submission=submission)
        if status != 202:
            return
        parent = submission['parentInvocationId']
        observation_url = 'http://127.0.0.1:18191' + submission['observationUrl']
        deadline = time.monotonic() + 15
        waiting = None
        # Keep the window short; the real relay's own timeout is not disabled.
        while time.monotonic() < deadline:
            current = v.rdc_observations()
            calls = v.rdc_delta(rpc_before, current)
            relay = [e for e in calls['relay'] if e['path'].endswith('/invocations:check')]
            held = [e for e in relay if e.get('responseGateId') == identifier and e.get('responseHeld')]
            if len(held) == 1:
                delayed_target = held[0].get('correlation', {}).get('targetAgentIds', [None])[0]
            others = [e for e in relay if e.get('correlation', {}).get('targetAgentIds')
                      in [[t] for t in targets if t != delayed_target] and e.get('responseSentMillis')]
            if len(held) == 1 and len(others) == 2:
                waiting = {'held': held, 'others': others}
                break
            _, observation = v.request(observation_url)
            if observation.get('finished'):
                break
            time.sleep(.05)
        evidence['waitingWindow'] = waiting
        evidence['delayedTarget'] = delayed_target
        evidence['rdcWindowCalls'] = calls
        if not waiting or not actual_allow(waiting['held'][0], delayed_target) or not all(
                actual_allow(e, e['correlation']['targetAgentIds'][0]) for e in waiting['others']):
            raise ValueError('Required real B/D allow and C held window was not reached')
        query_status, query = v.request('http://127.0.0.1:18191/demo/batches/' + parent)
        during_counts = v.execution_counts()
        _, observation = v.request(observation_url)
        # This is a pre-timeout scenario. If the window races with a real
        # timeout, preserve ERROR rather than credit the timeout as a delay test.
        if observation.get('finished'):
            raise ValueError('Delayed response window already timed out or finished')
        release_millis = int(time.time() * 1000)
        control('release')
        evidence.update(releaseMillis=release_millis, queryWhileHeld=query,
                        queryWhileHeldStatus=query_status, countsWhileHeld=during_counts)
        deadline = time.monotonic() + 65
        while time.monotonic() < deadline:
            _, observation = v.request(observation_url)
            if observation.get('finished'):
                break
            time.sleep(.2)
        scan = s.broker('scan', checkpoint=checkpoint)
        if scan.get('complete') is not True:
            raise ValueError('Broker scan incomplete')
        requests = checked_requests(scan['events'], parent, None, identifier)
        shape, phases, unique = phase_shape(requests, 3, targets)
        auths = [e for e in unique if e.get('phase') == 'AUTH']
        execs = [e for e in unique if e.get('phase') == 'EXEC']
        calls = v.rdc_delta(rpc_before, v.rdc_observations())
        relay = [e for e in calls['relay'] if e['path'].endswith('/invocations:check')]
        held = [e for e in relay if e.get('responseGateId') == identifier]
        auth_ids = {e.get('correlationId') for e in auths if e.get('correlationId')}
        verdicts = [e for e in scan['events'] if e.get('eventType') == 'A2A_AUTH_VERDICT'
                    and e.get('correlationId') in auth_ids]
        delayed_auth = [e for e in auths if e.get('targetServiceId') == delayed_target]
        delayed_ids = {e.get('correlationId') for e in delayed_auth}
        other_verdicts = [e for e in verdicts if e.get('correlationId') not in delayed_ids]
        checks = {
            'exactThreeAuthAndExec': shape,
            'realThreeAllows': len(relay) == 3 and all(sum(actual_allow(e, target)
                and e.get('correlation', {}).get('targetAgentIds') == [target] for e in relay) == 1
                for target in targets),
            'gateReleasedBeforeItsLeaseExpired': len(held) == 1 and held[0].get('responseGateExpired') is False
                and bool(held[0].get('responseSentMillis')) and not held[0].get('responseWriteFailed'),
            'heldCallMatchesDelayedAuth': len(held) == len(delayed_auth) == 1
                and any(value in {delayed_auth[0].get('messageId'), delayed_auth[0].get('correlationId')}
                        for value in (held[0].get('correlation', {}).get('requestId'),
                                      held[0].get('correlation', {}).get('conversationId'))),
            'otherTwoActualVerdictsArrivedBeforeRelease': len({e.get('correlationId') for e in other_verdicts
                if e.get('allowed') is True and e.get('storeTimestamp', release_millis) < release_millis}) == 2,
            'zeroExecBeforeRelease': len(execs) == 3 and all(e.get('storeTimestamp', 0) >= release_millis for e in execs),
            'zeroBusinessDeliveryBeforeRelease': not any(e['topic'].endswith('_deliver')
                and (e.get('parentInvocationId') == parent or e.get('correlationId') in auth_ids)
                and e.get('storeTimestamp', 0) < release_millis for e in scan['events']),
            'allAllowVerdictsBeforeAnyExec': len(auth_ids) == 3 and len(execs) == 3 and all(
                any(vd.get('allowed') is True and vd.get('correlationId') == cid
                    and vd.get('storeTimestamp', 0) <= min(e['storeTimestamp'] for e in execs) for vd in verdicts)
                for cid in auth_ids),
            'zeroInvokeWhileHeld': all(before[t]['processId'] == during_counts[t]['processId']
                and before[t]['invoked'] == during_counts[t]['invoked']
                and before[t]['injectedFailures'] == during_counts[t]['injectedFailures'] for t in before),
            'noCallerPermissionRpc': not any(e['path'].endswith('/invocations:check') for e in calls['caller']),
        }
        evidence.update(checks=checks, passed=all(checks.values()), events=scan['events'],
                        phaseCounts=phases, rdcCalls=calls, observation=observation)
    except Exception as error:
        evidence.update(passed=False, fixtureErrorType=type(error).__name__,
                        fixtureError='Real verdict window or observation prerequisite failed')
        raise
    finally:
        try:
            if owned:
                control('release')
        except Exception:
            evidence.update(passed=False, fixtureError='Owned response gate cleanup failed')
            raise
        finally:
            if expected_before is None:
                os.environ.pop('FEAT096_EXPECTED_AUTHORIZATION', None)
            else:
                os.environ['FEAT096_EXPECTED_AUTHORIZATION'] = expected_before
            save_safe(output, evidence, token)
