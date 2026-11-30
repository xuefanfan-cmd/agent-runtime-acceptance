"""Negative identity inputs through real APIs; adapter HTTP validation is never success."""
import os
import time
import uuid

from journey import checked_requests, save_safe

CASES = {'authIdentityMissing', 'authIdentityInvalid', 'authIdentityExpired', 'authDeny'}


def run_direct_missing(s, v, case, output):
    single = case == 'directOutcomeMissing'
    context = 'missing-direct-' + uuid.uuid4().hex
    headers = {'x-user-id': 'feat096-test-user'}
    evidence = {'case': case, 'passed': False, 'tokenIntentionallyOmitted': True}
    try:
        s.route(s.TARGETS[0])
        checkpoint, before = s.broker('checkpoint'), v.execution_counts()
        body = {'input': v.INPUT, 'contextId': context, 'stream': False}
        if single:
            body['agentId'] = s.TARGETS[0]
        else:
            body.update(targets=[{'agentId': s.TARGETS[0]}], timeoutMillis=10000)
        status, submission = v.request('http://127.0.0.1:18191/demo/'
            + ('single' if single else 'batches'), body, headers)
        evidence.update(httpStatus=status, submission=submission)
        if status != 202:
            return
        observed = {}
        deadline = time.monotonic() + (65 if single else 12)
        while time.monotonic() < deadline:
            _, observed = v.request('http://127.0.0.1:18191' + submission['observationUrl'])
            if observed.get('finished'):
                break
            time.sleep(.2)
        scan = s.broker('scan', checkpoint=checkpoint)
        if scan.get('complete') is not True:
            raise ValueError('Incomplete Broker observation')
        after = v.execution_counts()
        failure = observed.get('failure') or {}
        requests = [e for e in scan['events'] if e['topic'].endswith('_req')]
        checks = {
            'explicitMissingToken': observed.get('finished') is True
                and failure.get('code') == 'AUTH_MISSING',
            'noAuthExec': all(e.get('eventType') != 'A2A_CALL_AUTH_REQUEST'
                and e.get('phase') not in {'AUTH', 'EXEC'} for e in requests),
            'zeroDelivery': not any(e['topic'].endswith('_deliver') for e in scan['events']),
            'zeroInvoke': all(before[t]['processId'] == after[t]['processId']
                and before[t]['invoked'] == after[t]['invoked'] for t in before),
            'notSucceeded': observed.get('result') is None,
        }
        if not single:
            qstatus, query = v.request('http://127.0.0.1:18191/demo/batches/' + submission['parentInvocationId'])
            children = query.get('childResults') or []
            checks['failureQueryable'] = (qstatus == 200
                and query.get('parentInvocationId') == submission['parentInvocationId']
                and query.get('lifecycle') == 'SETTLED' and query.get('outcome') == 'NO_SUCCESS'
                and len(children) == 1 and bool(children[0].get('childInvocationId'))
                and children[0].get('targetAgentId') == s.TARGETS[0]
                and children[0].get('dispatchState') == 'FAILED'
                and (children[0].get('failure') or {}).get('code') == 'AUTH_MISSING'
                and (children[0].get('failure') or {}).get('stage') == 'IDENTITY'
                and children[0].get('runtimeTaskId') is None
                and children[0].get('resultRef') is None)
            checks['noRequestIncludingDirect'] = not requests
            evidence.update(queryStatus=qstatus, productQuery=query)
            if checks['failureQueryable']:
                from owned_restart import restart
                transitions = []
                evidence['restartTransitions'] = transitions
                old_pid = s.lifecycle_driver.owned('mainplan')
                new_pid = restart(s.lifecycle_driver, s.ROOT, 'mainplan', old_pid, transitions)
                recovered_status, recovered = v.request('http://127.0.0.1:18191/demo/batches/'
                    + submission['parentInvocationId'])
                recovery_scan = s.broker('scan', checkpoint=checkpoint)
                if recovery_scan.get('complete') is not True:
                    raise ValueError('Incomplete Broker observation after restart')
                recovered_counts = v.execution_counts()
                checks['newReadyCaller'] = new_pid != old_pid and s.lifecycle_driver.ready('mainplan')
                checks['sameRejectionAfterRestart'] = recovered_status == 200 and recovered == query
                checks['noBusinessAcrossRestart'] = not any(
                    e['topic'].endswith(('_req', '_deliver')) for e in recovery_scan['events'])
                checks['zeroInvokeAcrossRestart'] = all(
                    before[t]['processId'] == recovered_counts[t]['processId']
                    and before[t]['invoked'] == recovered_counts[t]['invoked'] for t in before)
                evidence.update(recoveredQueryStatus=recovered_status, recoveredQuery=recovered,
                    oldCallerPid=old_pid, newCallerPid=new_pid, recoveryEvents=recovery_scan['events'],
                    executionAfterRestart=recovered_counts)
        else:
            # A process-local observation is not persistent product query evidence.
            from single_query import observe as observe_query
            durable = observe_query(v, submission, scan['events'])
            evidence['singlePersistentQuery'] = durable
            query = durable['productQuery']
            checks['failureQueryable'] = bool(query) and 'AUTH_MISSING' in __import__('json').dumps(query)
            evidence['productQuery'] = query
        evidence.update(checks=checks, passed=all(checks.values()), observation=observed,
            events=scan['events'], executionBefore=before, executionAfter=after)
    finally:
        save_safe(output, evidence, '')


def expired_continuation_checks(events, calls, parent, context):
    """A24: no replacement credential or execution during the bounded batch interval.

    These are externally visible continuation checks, not a claim to inspect
    internal credential APIs or token refresh attempts that never reach the Bus.
    """
    requests = [e for e in events if e['topic'].endswith('_req')]
    permission = [e for e in calls['relay'] if e['path'].endswith('/invocations:check')]
    request_ids = {e.get('correlationId') for e in requests if e.get('correlationId')}
    request_ids.update(e.get('messageId') for e in requests if e.get('messageId'))
    return {
        'noRenewedCredentialOnBus': bool(requests) and all(
            e.get('authorizationMatchesExpected') is True
            and e.get('authorizationAbsentFromPayload') is True for e in requests),
        'noReplacementBatchOrMode': bool(requests) and all(e.get('phase') == 'AUTH'
            and e.get('parentInvocationId') == parent for e in requests),
        'noRenewedCredentialAtRdc': bool(permission) and all(
            e.get('authorizationMatchesExpected') is True and e.get('httpStatus') == 401
            and e.get('code') in {'AUTH_EXPIRED','AUTH_INVALID'} and not e.get('transportError')
            and (e.get('correlation', {}).get('requestId') in request_ids
                   or e.get('correlation', {}).get('conversationId') in {parent, context, *request_ids})
            for e in permission),
        'noDeliveryAcrossFullWindow': not any(e['topic'].endswith('_deliver') for e in events),
    }


def run_missing(s, v, case, output):
    # Missing-token input is rejected before permission can be granted.
    # Issued positive/negative credentials remain mandatory for the other cases.
    v.IDENTITY_MODE = 'unissued' if case == 'authIdentityMissing' else 'real'
    valid_headers = v.identity_headers()
    token = valid_headers['x-origin-authorization']
    invalid = case == 'authIdentityInvalid'
    expired = case == 'authIdentityExpired'
    negative_credential = invalid or expired
    deny = case == 'authDeny'
    expected_code = ('BATCH_PERMISSION_DENIED' if deny else 'AUTH_EXPIRED' if expired
                     else 'AUTH_INVALID' if invalid else 'AUTH_MISSING')
    headers = {key: value for key, value in valid_headers.items() if key != 'x-origin-authorization'}
    if negative_credential:
        variable = 'FEAT096_EXPIRED_AUTHORIZATION' if expired else 'FEAT096_INVALID_AUTHORIZATION'
        candidate = os.environ.get(variable, '').strip()
        if not candidate.startswith('Bearer ') or not candidate[7:].strip() or candidate == token:
            raise ValueError('Provide a distinct negative credential via ' + variable)
        headers['x-origin-authorization'] = candidate
    if deny:
        headers = dict(valid_headers)
    context = 'identity-' + str(uuid.uuid4())
    evidence = {'case': case, 'passed': False, 'baseline': [],
                'tokenIntentionallyOmitted': not (negative_credential or deny)}
    expected_before = os.environ.get('FEAT096_EXPECTED_AUTHORIZATION')
    configured = False
    try:
        # Establish the required real per-target permission state before the Bus call.
        for target in ([] if case == 'authIdentityMissing' else s.TARGETS):
            status, decision = v.request('http://127.0.0.1:18097/v2/authorization/invocations:check', {
                'requestId': context + '-' + target, 'conversationId': context,
                'callerAgentId': 'travel-mainplan', 'targetAgentIds': [target],
                'operation': 'SendMessage'}, valid_headers)
            rows = decision.get('results') or []
            allowed = (status == 200 and decision.get('allAllowed') is True and len(rows) == 1
                       and rows[0].get('agentId') == target and rows[0].get('allowed') is True
                       and rows[0].get('code') != 'BYPASSED')
            required_deny = deny and target == s.TARGETS[1]
            denied = (status == 200 and decision.get('allAllowed') is False and len(rows) == 1
                      and rows[0].get('agentId') == target and rows[0].get('allowed') is False
                      and rows[0].get('code') == 'CALLER_NOT_AUTHORIZED'
                      and bool(rows[0].get('stage') or decision.get('stage'))
                      and bool(rows[0].get('decisionId') or decision.get('decisionId')))
            evidence['baseline'].append({'target': target, 'httpStatus': status, 'actualAllow': allowed,
                                         'requiredDeny': required_deny, 'actualDeny': denied})
            if not (denied if required_deny else allowed):
                raise ValueError('Required real per-target permission baseline unavailable')
        if negative_credential:
            status, decision = v.request('http://127.0.0.1:18097/v2/authorization/invocations:check', {
                'requestId': context + '-negative-preflight', 'conversationId': context,
                'callerAgentId': 'travel-mainplan', 'targetAgentIds': [s.TARGETS[0]],
                'operation': 'SendMessage'}, headers)
            evidence['negativeBaseline'] = {'httpStatus': status, 'code': decision.get('code')}
            if expired:
                from identity_controls import introspect
                independently_expired=introspect(candidate).get('active') is False
                evidence['issuerConfirmsExpired']=independently_expired
                if not independently_expired or status!=401:
                    raise ValueError('Issuer-expired token must reach real identity rejection')
                # Wrong AUTH_INVALID vs AUTH_EXPIRED is a measurable error-code
                # failure, not a missing test credential prerequisite.
            elif status != 401 or decision.get('code') != expected_code:
                raise ValueError('Real RDC did not return the required identity classification')
        if negative_credential or deny:
            # Install only an in-memory equality comparison; never persist the credential.
            configured = True
            status, control = v.request('http://127.0.0.1:18097/_demo/expected-authorization', {}, headers)
            if status != 200 or control.get('configured') is not True:
                raise ValueError('RDC token comparison unavailable')
            os.environ['FEAT096_EXPECTED_AUTHORIZATION'] = headers['x-origin-authorization']
        checkpoint = s.broker('checkpoint')
        before, rpc_before = v.execution_counts(), v.rdc_observations()
        status, submission = v.request('http://127.0.0.1:18191/demo/batches', {
            'targets': [{'agentId': target} for target in s.TARGETS], 'input': v.INPUT,
            'contextId': context, 'stream': False, 'timeoutMillis': 10000}, headers)
        evidence.update(httpStatus=status, submission=submission)
        if status != 202:
            # Spring missing-header errors or arbitrary constructor validation are not AUTH_MISSING.
            save_safe(output, evidence, token)
            return
        parent = submission['parentInvocationId']
        observation = {}
        observation_started = time.monotonic()
        deadline = observation_started + 12
        # Observe through the configured batch deadline even if the negative result arrives early.
        while time.monotonic() < deadline:
            _, observation = v.request('http://127.0.0.1:18191' + submission['observationUrl'])
            time.sleep(.25)
        query_status, query = v.request('http://127.0.0.1:18191/demo/batches/' + parent)
        scan = s.broker('scan', checkpoint=checkpoint)
        if scan.get('complete') is not True:
            raise ValueError('Incomplete Broker observation')
        events = scan['events']
        requests = checked_requests(events, parent, None, context)
        correlations = {e.get('correlationId') for e in requests if e.get('correlationId')}
        failure = observation.get('failure') or {}
        after = v.execution_counts()
        calls = v.rdc_delta(rpc_before, v.rdc_observations())
        checks = {
            'productExplicitIdentityError': observation.get('finished') is True
                and failure.get('type') == 'InvocationAuthorizationException' and failure.get('code') == expected_code,
            'credentialPreserved': (bool(requests) and all(e.get('authorizationMatchesExpected') is True for e in requests))
                if negative_credential or deny else all(e.get('authorizationPresent') is False for e in requests),
            'noExecOrDowngrade': all(e.get('phase') == 'AUTH' for e in requests),
            'noBusinessDelivery': not any(e['topic'].endswith('_deliver')
                and (e.get('correlationId') in correlations or e.get('parentInvocationId') == parent) for e in events),
            'zeroInvoke': all(before[t]['processId'] == after[t]['processId']
                and before[t]['invoked'] == after[t]['invoked']
                and before[t]['injectedFailures'] == after[t]['injectedFailures'] for t in before),
            'noSuccessfulAdmission': query_status == 404 or (query_status == 200
                and query.get('lifecycle') not in {'ADMITTED', 'DISPATCHING', 'ACTIVE'}
                and query.get('outcome') != 'ALL_SUCCEEDED'
                and not any(c.get('runtimeTaskId') for c in query.get('childResults', []))),
            'noCallerPermissionCheck': not any(e['path'].endswith('/invocations:check') for e in calls['caller']),
        }
        if negative_credential or deny:
            request_ids = correlations | {e.get('messageId') for e in requests if e.get('messageId')}
            relay = [e for e in calls['relay'] if e['path'].endswith('/invocations:check')
                     and (e.get('correlation', {}).get('requestId') in request_ids
                          or e.get('correlation', {}).get('conversationId') in {parent, context} | request_ids)]
            verdicts = [e for e in events if e.get('eventType') == 'A2A_AUTH_VERDICT'
                        and e.get('correlationId') in correlations]
            if negative_credential:
                checks['actualRdcRejectsSameCredential'] = bool(relay) and all(
                    e.get('httpStatus') == 401 and e.get('code') == expected_code
                    and e.get('authorizationMatchesExpected') is True and not e.get('transportError') for e in relay)
                checks['relayPreservesIdentityError'] = bool(verdicts) and all(
                    e.get('allowed') is False and e.get('code') == expected_code for e in verdicts)
            else:
                denied_target = s.TARGETS[1]
                actual_denials = [(e, r) for e in relay for r in e.get('results', [])
                                  if r.get('agentId') == denied_target and r.get('allowed') is False]
                checks['actualPermissionDenyAtRdc'] = bool(actual_denials) and all(
                    e.get('httpStatus') == 200 and e.get('allAllowed') is False
                    and e.get('authorizationMatchesExpected') is True
                    and bool(r.get('stage') or e.get('stage'))
                    and bool(r.get('decisionId') or e.get('decisionId'))
                    and r.get('code') == 'CALLER_NOT_AUTHORIZED' for e, r in actual_denials)
                details = failure.get('denialDetails') or []
                expected_details = {(r.get('agentId'), r.get('code'), r.get('stage') or e.get('stage'),
                                     r.get('decisionId') or e.get('decisionId')) for e, r in actual_denials}
                checks['callerRetainsExactDenialDetails'] = bool(details) and all(
                    isinstance(d, dict) and (d.get('agentId'), d.get('code'), d.get('stage'),
                    d.get('decisionId') or failure.get('decisionId')) in expected_details
                    for d in details) and {d.get('agentId') for d in details if isinstance(d, dict)} == {denied_target}
                checks['notIdentityOrDependencyError'] = bool(relay) and all(e.get('httpStatus') == 200
                    and not e.get('transportError') for e in relay)
                evidence['actualPermissionDenials'] = [{'target': r.get('agentId'), 'code': r.get('code'),
                    'stage': r.get('stage') or e.get('stage'), 'decisionId': r.get('decisionId') or e.get('decisionId')}
                    for e, r in actual_denials]
        if expired:
            checks.update(expired_continuation_checks(events, calls, parent, context))
            evidence['observationWindowSeconds'] = time.monotonic() - observation_started
            evidence['noRefreshObservationScope'] = 'Bus requests and Relay RDC calls through batch deadline'
        evidence.update(checks=checks, passed=all(checks.values()), observation=observation,
                        queryStatus=query_status, productQuery=query, events=events, rdcCalls=calls,
                        executionBefore=before, executionAfter=after)
        save_safe(output, evidence, token)
    except Exception as error:
        evidence.update(passed=False, fixtureErrorType=type(error).__name__,
                        fixtureError='Identity/permission precondition or observation failed')
        save_safe(output, evidence, token)
        raise
    finally:
        if expected_before is None:
            os.environ.pop('FEAT096_EXPECTED_AUTHORIZATION', None)
        else:
            os.environ['FEAT096_EXPECTED_AUTHORIZATION'] = expected_before
        if configured:
            try:
                status, control = v.request('http://127.0.0.1:18097/_demo/expected-authorization', {})
                if status != 200 or control.get('configured') is not False:
                    raise ValueError('Expected authorization was not cleared')
            except (OSError, ValueError):
                evidence.update(passed=False, fixtureError='RDC equality secret cleanup failed')
                save_safe(output, evidence, token)
                raise
