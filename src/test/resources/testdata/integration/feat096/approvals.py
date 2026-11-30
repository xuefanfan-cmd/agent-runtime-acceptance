"""A20: real AUTH control, then EXEC with an absent or mismatched approval scope."""
import os
import json
import time
import uuid
from pathlib import Path

from journey import save_safe
from verdicts import actual_allow

CASES = {'approvalMissing', 'approvalWrongTarget', 'approvalWrongParent', 'approvalExpired'}


def run_no_downgrade(s, v, output):
    """Use a real original N=3 batch; inject EXEC only after its AUTH rejects."""
    v.IDENTITY_MODE = 'unissued'
    headers = v.identity_headers()
    token = headers['x-origin-authorization']
    previous = os.environ.get('FEAT096_EXPECTED_AUTHORIZATION')
    os.environ['FEAT096_EXPECTED_AUTHORIZATION'] = token
    evidence = {'case': 'wireNoDowngrade', 'passed': False, 'originalN': 3}
    try:
        routes = {t: s.route(t) for t in s.TARGETS}
        before = v.execution_counts()
        initial = s.broker('checkpoint')
        status, submitted = v.request('http://127.0.0.1:18191/demo/batches', {
            'targets': [{'agentId': t} for t in s.TARGETS], 'input': v.INPUT,
            'contextId': 'no-downgrade-' + uuid.uuid4().hex, 'timeoutMillis': 30000}, headers)
        if status != 202:
            raise ValueError('Original batch unavailable')
        parent = submitted['parentInvocationId']
        deadline = time.monotonic() + 20
        while time.monotonic() < deadline:
            _, observed = v.request('http://127.0.0.1:18191' + submitted['observationUrl'])
            if observed.get('finished'):
                break
            time.sleep(.2)
        scan = s.broker('scan', checkpoint=initial)
        auth = {e['targetServiceId']: e for e in scan['events']
                if e.get('phase') == 'AUTH' and e['topic'].endswith('_req')
                and e.get('parentInvocationId') == parent}
        verdict_ids = {e.get('correlationId') for e in scan['events']
                       if e.get('eventType') == 'A2A_AUTH_VERDICT' and e.get('allowed') is False}
        if (scan.get('complete') is not True or set(auth) != set(s.TARGETS)
                or not {e['correlationId'] for e in auth.values()}.issubset(verdict_ids)):
            raise ValueError('Real original three-target denied AUTH prerequisite missing')
        checkpoint, calls_before = s.broker('checkpoint'), v.rdc_observations()
        sent = {s.inject_message('EXEC', parent, t, routes[t], child=auth[t]['childInvocationId'])['messageId']
                for t in s.TARGETS}
        deadline = time.monotonic() + 12
        while time.monotonic() < deadline:
            time.sleep(.25)
        scan = s.broker('scan', checkpoint=checkpoint)
        if scan.get('complete') is not True:
            raise ValueError('Complete post-EXEC observation required')
        events = scan['events']
        rejected = {e.get('correlationId') for e in events if e.get('eventType') == 'A2A_AUTH_VERDICT'
                    and e.get('allowed') is False and e.get('code') == 'NO_APPROVAL'}
        requests = [e for e in events if e['topic'].endswith('_req')]
        calls, after = v.rdc_delta(calls_before, v.rdc_observations()), v.execution_counts()
        checks = {
            'threeOriginalExecRejected': sent.issubset(rejected),
            'noDirectOrExtraRequest': bool(requests) and {e.get('messageId') for e in requests} == sent
                and all(e.get('phase') == 'EXEC' and e.get('parentInvocationId') == parent for e in requests),
            'noPermissionRecheck': not any(e['path'].endswith('/invocations:check')
                for rows in calls.values() for e in rows),
            'zeroDelivery': not any(e['topic'].endswith('_deliver') for e in events),
            'zeroInvoke': all(before[t]['processId'] == after[t]['processId']
                and before[t]['invoked'] == after[t]['invoked'] for t in before),
        }
        evidence.update(passed=all(checks.values()), checks=checks, originalAuth=scan['events'] if not auth else list(auth.values()),
                        parentInvocationId=parent, events=events, calls=calls)
    finally:
        if previous is None:
            os.environ.pop('FEAT096_EXPECTED_AUTHORIZATION', None)
        else:
            os.environ['FEAT096_EXPECTED_AUTHORIZATION'] = previous
        save_safe(output, evidence, token)


def run_absent_approval(s, v, output):
    # No AUTH has ever existed for this fresh parent. Nonempty diagnostic identity
    # cannot grant approval; the required rejection occurs before business invoke.
    v.IDENTITY_MODE = 'unissued'
    token = v.identity_headers()['x-origin-authorization']
    previous = os.environ.get('FEAT096_EXPECTED_AUTHORIZATION')
    os.environ['FEAT096_EXPECTED_AUTHORIZATION'] = token
    parent = 'no-approval-' + str(uuid.uuid4())
    child = 'child-' + str(uuid.uuid4())
    evidence = {'case': 'approvalMissing', 'passed': False, 'noAuthEverSubmitted': True}
    try:
        target = s.TARGETS[0]
        route = s.route(target)
        before, calls_before = v.execution_counts(), v.rdc_observations()
        checkpoint = s.broker('checkpoint')
        sent = s.inject_message('EXEC', parent, target, route, child=child)
        time.sleep(8)
        scan = s.broker('scan', checkpoint=checkpoint)
        if scan.get('complete') is not True:
            raise ValueError('Incomplete Broker observation')
        after = v.execution_counts()
        calls = v.rdc_delta(calls_before, v.rdc_observations())
        checks = rejection_checks(scan['events'], sent['messageId'], parent, target,
                                  child, before, after, calls)
        evidence.update(checks=checks, passed=all(checks.values()), events=scan['events'],
                        rdcCalls=calls, executionBefore=before, executionAfter=after)
    finally:
        if previous is None:
            os.environ.pop('FEAT096_EXPECTED_AUTHORIZATION', None)
        else:
            os.environ['FEAT096_EXPECTED_AUTHORIZATION'] = previous
        save_safe(output, evidence, token)


def verified_ttl(s, expiry):
    settings = json.loads((s.ROOT / '.run/relay-settings.json').read_text(encoding='utf-8'))
    pid = s.lifecycle_driver.owned('relay')
    ttl = settings.get('approvalTtlSeconds')
    if not pid or settings.get('pid') != pid or type(ttl) is not int:
        raise ValueError('TTL configuration does not identify the running Relay')
    # Inspect only the configured TTL value; never retain the process environment.
    raw = Path(f'/proc/{pid}/environ').read_bytes().split(b'\0')
    setting = next((item.partition(b'=')[2] for item in raw
                    if item.startswith(b'DEMO_APPROVAL_TTL_SECONDS=')), b'1800')
    if int(setting) != ttl or (not 1 <= ttl <= 60 if expiry else ttl < 180):
        raise ValueError('Relay TTL does not match the required bounded test window')
    return pid, ttl


def rejection_checks(events, identifier, parent, target, child, before, after, calls, correlation_id=None):
    correlation_id = correlation_id or identifier
    related = [e for e in events if e.get('correlationId') == correlation_id]
    requests = [e for e in related if e['topic'].endswith('_req')]
    verdicts = [e for e in related if e.get('eventType') == 'A2A_AUTH_VERDICT']
    # This fixture owns an idle observation interval. Check all deliveries and
    # requests, including any whose correlation was incorrectly rewritten.
    all_requests = [e for e in events if e['topic'].endswith('_req')]
    return {
        'injectedExecObserved': bool(requests) and {e.get('messageId') for e in requests} == {identifier}
            and all(e.get('phase') == 'EXEC' and e.get('parentInvocationId') == parent
                    and e.get('targetServiceId') == target
                    and e.get('childInvocationId') == child
                    and e.get('eventType') == 'A2A_CALL_REQUESTED'
                    and e.get('authorizationMatchesExpected') is True
                    and e.get('authorizationAbsentFromPayload') is True for e in requests),
        'explicitNoApproval': bool(verdicts) and all(e.get('allowed') is False
            and e.get('code') == 'NO_APPROVAL' for e in verdicts),
        'rejectionAfterExec': bool(requests) and bool(verdicts)
            and all(type(e.get('storeTimestamp')) is int for e in requests + verdicts)
            and min(e.get('storeTimestamp', 0) for e in verdicts)
                >= min(e.get('storeTimestamp', 0) for e in requests),
        'zeroDelivery': not any(e['topic'].endswith('_deliver') for e in events),
        'zeroInvoke': all(before[t]['processId'] == after[t]['processId']
            and before[t]['invoked'] == after[t]['invoked']
            and before[t]['injectedFailures'] == after[t]['injectedFailures'] for t in before),
        'noPermissionRecheck': not any(e['path'].endswith('/invocations:check')
            for rows in calls.values() for e in rows),
        'noFallbackRequest': all(e.get('phase') == 'EXEC' and e.get('messageId') == identifier
            and e.get('correlationId') == correlation_id and e.get('parentInvocationId') == parent
            and e.get('childInvocationId') == child and e.get('targetServiceId') == target
            for e in all_requests),
    }


def original_scope_checks(events, identifier, parent, target, child, calls, correlation_id=None):
    """Positive control after a cross-parent rejection, using the original approval."""
    requests = [e for e in events if e['topic'].endswith('_req')]
    deliveries = [e for e in events if e['topic'].endswith('_deliver')]

    def matches(event):
        return (event.get('correlationId') == (correlation_id or identifier)
                and event.get('parentInvocationId') == parent
                and event.get('childInvocationId') == child
                and event.get('targetServiceId') == target
                and event.get('authorizationMatchesExpected') is True)

    return {
        'originalScopeExecOnly': bool(requests) and all(matches(e)
            and e.get('messageId') == identifier and e.get('phase') == 'EXEC'
            and e.get('eventType') == 'A2A_CALL_REQUESTED' for e in requests),
        'originalApprovalStillUsable': bool(deliveries) and all(matches(e) for e in deliveries),
        'noNewPermissionDecision': not any(e['path'].endswith('/invocations:check')
            for rows in calls.values() for e in rows),
        'noContradictoryRejection': not any(e.get('eventType') == 'A2A_AUTH_VERDICT'
            and e.get('correlationId') == (correlation_id or identifier) and e.get('allowed') is not True for e in events),
    }


def run_approval(s, v, case, output):
    if case == 'approvalMissing':
        return run_absent_approval(s, v, output)
    v.IDENTITY_MODE = 'real'
    headers = v.identity_headers()
    token = headers['x-origin-authorization']
    context = 'approval-' + str(uuid.uuid4())
    evidence = {'case': case, 'passed': False, 'baseline': []}
    previous = os.environ.get('FEAT096_EXPECTED_AUTHORIZATION')
    os.environ['FEAT096_EXPECTED_AUTHORIZATION'] = token
    configured = False
    try:
        # Check both identities/permissions through the real RDC before testing
        # approval scope. These setup calls are excluded from EXEC RPC counts.
        for target in s.TARGETS[:2]:
            status, decision = v.request('http://127.0.0.1:18097/v2/authorization/invocations:check', {
                'requestId': context + '-' + target, 'conversationId': context,
                'callerAgentId': 'travel-mainplan', 'targetAgentIds': [target],
                'operation': 'SendMessage'}, headers)
            allowed = actual_allow(dict(decision, httpStatus=status), target)
            evidence['baseline'].append({'target': target, 'httpStatus': status, 'allowed': allowed})
            if not allowed:
                raise ValueError('Real permission baseline unavailable')
        status, control = v.request('http://127.0.0.1:18097/_demo/expected-authorization', {}, headers)
        if status != 200 or control.get('configured') is not True:
            raise ValueError('Token comparison unavailable')
        configured = True
        control_parent = context + '-approved'
        target = s.TARGETS[0]
        registered = s.route(target)
        if case in {'approvalWrongTarget', 'approvalWrongParent', 'approvalExpired'}:
            relay_pid, ttl = verified_ttl(s, case == 'approvalExpired')
            evidence.update(approvalTtlSeconds=ttl, relayPid=relay_pid)
        approval_started = time.monotonic()
        before_auth = v.execution_counts()
        rpc_before = v.rdc_observations()
        checkpoint = s.broker('checkpoint')
        # Use the public AUTH event and probe payload; never fabricate a verdict.
        sent = s.inject_message('AUTH', control_parent, target, registered)
        control_id = sent['messageId']
        deadline = time.monotonic() + 20
        scan = {}
        verdicts = []
        while time.monotonic() < deadline:
            scan = s.broker('scan', checkpoint=checkpoint)
            if scan.get('complete') is not True:
                raise ValueError('Control AUTH observation incomplete')
            verdicts = [e for e in scan['events'] if e.get('correlationId') == control_id
                        and e.get('eventType') == 'A2A_AUTH_VERDICT']
            if verdicts:
                break
            time.sleep(.2)
        calls = v.rdc_delta(rpc_before, v.rdc_observations())
        relay = [e for e in calls['relay'] if e['path'].endswith('/invocations:check')
                 and control_id in e.get('correlation', {}).values()]
        control_requests = [e for e in scan.get('events', []) if e['topic'].endswith('_req')
                            and e.get('correlationId') == control_id]
        after_auth = v.execution_counts()
        valid_control = (bool(control_requests) and all(e.get('phase') == 'AUTH'
            and e.get('parentInvocationId') == control_parent
            and e.get('childInvocationId') == control_id
            and e.get('targetServiceId') == target
            and e.get('eventType') == 'A2A_CALL_AUTH_REQUEST'
            and e.get('authorizationMatchesExpected') is True
            and e.get('authorizationAbsentFromPayload') is True for e in control_requests)
            and bool(verdicts) and all(e.get('allowed') is True for e in verdicts)
            and len(relay) == 1 and actual_allow(relay[0], target)
            and relay[0].get('authorizationMatchesExpected') is True
            and all(before_auth[t]['processId'] == after_auth[t]['processId']
                and before_auth[t]['invoked'] == after_auth[t]['invoked']
                and before_auth[t]['injectedFailures'] == after_auth[t]['injectedFailures'] for t in before_auth)
            and not any(e['topic'].endswith('_deliver') and e.get('correlationId') == control_id
                        for e in scan['events']))
        evidence['controlAuth'] = {'valid': valid_control, 'events': scan.get('events'), 'rdcCalls': calls}
        if not valid_control:
            raise ValueError('Real AUTH control did not establish protocol/identity and approval')
        parent = control_parent if case in {'approvalWrongTarget', 'approvalExpired'} else context + '-never-approved'
        if case == 'approvalExpired':
            # Approval is saved before allow. Waiting one complete TTL from the
            # observed allow is conservative, independent of Redis internal keys.
            expiry_checkpoint = s.broker('checkpoint')
            observed_allow = time.monotonic()
            expires_after = observed_allow + ttl + 1
            while time.monotonic() < expires_after:
                if s.lifecycle_driver.owned('relay') != relay_pid:
                    raise ValueError('Relay changed during the expiry window')
                time.sleep(min(.25, max(0, expires_after - time.monotonic())))
            evidence['waitAfterAllowSeconds'] = time.monotonic() - observed_allow
            expiry_scan = s.broker('scan', checkpoint=expiry_checkpoint)
            evidence['expiryWindowEvents'] = expiry_scan.get('events', [])
            if expiry_scan.get('complete') is not True or any(e['topic'].endswith('_req')
                    and e.get('phase') == 'AUTH' and e.get('parentInvocationId') == parent
                    for e in expiry_scan.get('events', [])):
                raise ValueError('Incomplete expiry observation or approval renewal during TTL wait')
            # Same credential must still be valid: token expiry is a separate Oracle.
            status, decision = v.request('http://127.0.0.1:18097/v2/authorization/invocations:check', {
                'requestId': context + '-after-ttl', 'conversationId': context,
                'callerAgentId': 'travel-mainplan', 'targetAgentIds': [target],
                'operation': 'SendMessage'}, headers)
            evidence['identityAfterTtl'] = {'httpStatus': status,
                'actualAllow': actual_allow(dict(decision, httpStatus=status), target)}
            if not evidence['identityAfterTtl']['actualAllow']:
                raise ValueError('Credential/permission changed during expiry wait')
        if case == 'approvalWrongTarget':
            target = s.TARGETS[1]
            registered = s.route(target)
        checkpoint = s.broker('checkpoint')
        before, rpc_before = v.execution_counts(), v.rdc_observations()
        # Missing approval has a fresh child. Cross-parent misuse deliberately
        # retains the approved child, target and credential, changing only parent.
        exec_child = context + '-unapproved-child' if case == 'approvalMissing' else control_id
        sent = s.inject_message('EXEC', parent, target, registered, child=exec_child, correlation_id=control_id)
        identifier = sent['messageId']
        evidence.update(execMessageId=identifier, parent=parent, target=target)
        deadline = time.monotonic() + 15
        # Keep observing after an early rejection, to detect unintended later
        # delivery or fallback. This is an observation budget, not a product SLA.
        while time.monotonic() < deadline:
            scan = s.broker('scan', checkpoint=checkpoint)
            if scan.get('complete') is not True:
                raise ValueError('EXEC observation incomplete')
            time.sleep(.2)
        after = v.execution_counts()
        calls = v.rdc_delta(rpc_before, v.rdc_observations())
        checks = rejection_checks(scan['events'], identifier, parent, target, exec_child, before, after, calls,
                                  correlation_id=control_id)
        if case in {'approvalWrongTarget', 'approvalWrongParent'}:
            elapsed = time.monotonic() - approval_started
            evidence['approvalWindowElapsedSeconds'] = elapsed
            if elapsed >= evidence['approvalTtlSeconds']:
                raise ValueError('Approval expired before scope observation completed')
            if s.lifecycle_driver.owned('relay') != relay_pid:
                raise ValueError('Relay changed during the scope observation')
        if case == 'approvalExpired':
            checks['sameApprovalScopeAndChild'] = any(e['topic'].endswith('_req')
                and e.get('messageId') == identifier and e.get('childInvocationId') == control_id
                and e.get('parentInvocationId') == control_parent and e.get('targetServiceId') == target
                for e in scan['events'])
            checks['sameRelayThroughExpiry'] = s.lifecycle_driver.owned('relay') == relay_pid
            checks['noRenewalAuth'] = not any(e['topic'].endswith('_req') and e.get('phase') == 'AUTH'
                and e.get('parentInvocationId') == parent for e in scan['events'])
        else:
            checks['noAuthForRejectedScope'] = not any(e['topic'].endswith('_req')
                and e.get('parentInvocationId') == parent and e.get('targetServiceId') == target
                and e.get('phase') == 'AUTH' for e in evidence['controlAuth']['events'] + scan['events'])
        evidence.update(checks=checks, passed=all(checks.values()), events=scan['events'],
                        rdcCalls=calls, executionBefore=before, executionAfter=after)
        if case == 'approvalWrongParent':
            checks['onlyParentChangedFromApprovedScope'] = parent != control_parent and exec_child == control_id
            # Do not send a second EXEC after an unexpected execution or an
            # invalid rejection: preserve that failure without creating duplicates.
            if all(checks.values()):
                positive_start = s.broker('checkpoint')
                positive_rpc = v.rdc_observations()
                positive = s.inject_message('EXEC', control_parent, target, registered, child=control_id,
                                            correlation_id=control_id)
                deadline = time.monotonic() + 20
                while time.monotonic() < deadline:
                    positive_scan = s.broker('scan', checkpoint=positive_start)
                    if positive_scan.get('complete') is not True:
                        raise ValueError('Original scope control observation incomplete')
                    if any(e['topic'].endswith('_deliver') for e in positive_scan['events']):
                        break
                    time.sleep(.2)
                positive_calls = v.rdc_delta(positive_rpc, v.rdc_observations())
                positive_checks = original_scope_checks(positive_scan['events'], positive['messageId'],
                    control_parent, target, control_id, positive_calls, correlation_id=control_id)
                elapsed = time.monotonic() - approval_started
                if elapsed >= ttl or s.lifecycle_driver.owned('relay') != relay_pid:
                    raise ValueError('Original scope control left the same Relay/approval TTL window')
                evidence['originalScopeControl'] = {'checks': positive_checks, 'events': positive_scan['events'],
                    'rdcCalls': positive_calls, 'elapsedSinceAuthSeconds': elapsed}
                checks['originalScopeControlPassed'] = all(positive_checks.values())
            else:
                checks['originalScopeControlPassed'] = False
            evidence['passed'] = all(checks.values())
    except Exception as error:
        evidence.update(passed=False, fixtureErrorType=type(error).__name__,
                        fixtureError='Approval control or observation prerequisite failed')
        raise
    finally:
        try:
            if configured:
                status, result = v.request('http://127.0.0.1:18097/_demo/expected-authorization', {})
                if status != 200 or result.get('configured') is not False:
                    evidence.update(passed=False, fixtureError='Expected authorization cleanup failed')
                    raise ValueError('Observer cleanup failed')
        finally:
            if previous is None:
                os.environ.pop('FEAT096_EXPECTED_AUTHORIZATION', None)
            else:
                os.environ['FEAT096_EXPECTED_AUTHORIZATION'] = previous
            save_safe(output, evidence, token)
