"""FEAT096 A10/A19: real approvals survive loss of Relay's permission connection."""
import os
import time
import uuid
import concurrent.futures
from http.client import RemoteDisconnected
from urllib.error import URLError

from approvals import rejection_checks, verified_ttl
from journey import save_safe
from verdicts import actual_allow
from owned_restart import restart


def exec_checks(events, parent, approved, sent, calls):
    identifiers={parent,*approved.values(),*sent.values()}
    events=[e for e in events if any(e.get(k) in identifiers for k in
        ('parentInvocationId','childInvocationId','correlationId','messageId'))]
    calls={role:[e for e in rows if any(isinstance(value,str) and value in identifiers
        for value in e.get('correlation',{}).values())] for role,rows in calls.items()}
    requests = [e for e in events if e['topic'].endswith('_req')]
    deliveries = [e for e in events if e['topic'].endswith('_deliver')]

    def matches(event):
        target = event.get('targetServiceId')
        return (target in sent and event.get('correlationId') == approved[target]
                and event.get('parentInvocationId') == parent
                and event.get('childInvocationId') == approved[target]
                and event.get('authorizationMatchesExpected') is True)

    identities = [e for e in calls['callee'] if e['path'].endswith('/identities:verify')]
    associations = {parent, *approved.values(), *sent.values()}
    return {
        'exactApprovedExecs': len(sent) == 3 and len(set(sent.values())) == 3
            and {e.get('messageId') for e in requests} == set(sent.values())
            and all(matches(e) and e.get('phase') == 'EXEC'
                    and e.get('messageId') == sent[e['targetServiceId']]
                    and e.get('authorizationAbsentFromPayload') is True for e in requests),
        'allApprovedTargetsDelivered': {e.get('targetServiceId') for e in deliveries} == set(approved)
            and all(matches(e) for e in deliveries),
        'noPermissionRecheck': not any(e['path'].endswith('/invocations:check')
            for role in calls.values() for e in role),
        'calleeIdentityChannelStillWorks': {e.get('correlation', {}).get('agentId') for e in identities}
            == set(approved) and all(e.get('httpStatus') == 200
                and e.get('identityResult') == 'OK' and e.get('roleQueryResult') == 'OK'
                and e.get('authorizationMatchesExpected') is True and not e.get('transportError')
                and any(isinstance(value, str) and value in associations
                        for value in e.get('correlation', {}).values())
                for e in identities),
        'noExecRejection': not any(e.get('eventType') == 'A2A_AUTH_VERDICT'
            and e.get('correlationId') in set(approved.values()) and e.get('allowed') is not True for e in events),
    }


def restart_interval_checks(events, calls, parent=None, children=()):
    # Relay restart can redeliver unrelated historical messages. Only the
    # original committed approval scope proves renewal of this batch.
    if parent is not None:
        identifiers = {parent, *children}
        events = [e for e in events if any(e.get(k) in identifiers for k in
            ('parentInvocationId', 'childInvocationId', 'correlationId', 'messageId'))]
        calls = {role: [e for e in rows if any(isinstance(value, str) and value in identifiers
            for value in e.get('correlation', {}).values())] for role, rows in calls.items()}
    return {
        'noRenewalOrExecutionDuringRestart': not any(e['topic'].endswith(('_req', '_deliver'))
                                                   for e in events),
        'noPermissionDecisionDuringRestart': not any(e['path'].endswith('/invocations:check')
            for role in calls.values() for e in role),
    }


def restart_relay(s, v, parent, target, route, child, pid, ttl, evidence):
    """Restart only the owned Relay, preserving its actual environment in memory."""
    if not s.lifecycle_driver.ready('relay') or s.lifecycle_driver.owned('relay') != pid:
        raise ValueError('Owned Relay must be ready before restart')
    if ttl < 600:
        raise ValueError('Restart scenario requires TTL >=600 seconds for a bounded observation window')
    checkpoint, rpc_before = s.broker('checkpoint'), v.rdc_observations()
    transitions = []
    evidence['relayLifecycle'] = transitions
    restart(s.lifecycle_driver, s.ROOT, 'relay', pid, transitions)
    new_pid, new_ttl = verified_ttl(s, False)
    if new_pid == pid or new_ttl != ttl or not s.lifecycle_driver.ready('relay'):
        raise ValueError('Relay restart/TTL preservation was not verified')
    evidence.update(originalRelayPid=pid, restartedRelayPid=new_pid)
    scan = s.broker('scan', checkpoint=checkpoint)
    calls = v.rdc_delta(rpc_before, v.rdc_observations())
    if scan.get('complete') is not True:
        raise ValueError('Restart observation incomplete')
    approved_children = [row['events'][0].get('correlationId') for row in evidence['authControls']]
    checks = restart_interval_checks(scan['events'], calls, parent, approved_children)
    evidence['restartChecks'] = checks
    evidence['restartEvents'] = scan['events']
    evidence['restartRdcCalls'] = calls
    # Negative control: a restarted Relay must still reject an unapproved scope.
    # Preserve any violation; do not send further executions after it.
    if not all(checks.values()):
        return new_pid, False
    foreign_parent = parent + '-unapproved'
    checkpoint, before, rpc_before = s.broker('checkpoint'), v.execution_counts(), v.rdc_observations()
    identifier = s.inject_message('EXEC', foreign_parent, target, route, child=child)['messageId']
    deadline = time.monotonic() + 12
    while time.monotonic() < deadline:
        scan = s.broker('scan', checkpoint=checkpoint)
        if scan.get('complete') is not True:
            raise ValueError('Post-restart negative control observation incomplete')
        time.sleep(.2)
    calls = v.rdc_delta(rpc_before, v.rdc_observations())
    scope={identifier,foreign_parent}
    scoped_events=[e for e in scan['events'] if e.get('correlationId')==identifier
        or e.get('parentInvocationId')==foreign_parent]
    scoped_calls={role:[e for e in rows if any(isinstance(value,str) and value in scope
        for value in e.get('correlation',{}).values())] for role,rows in calls.items()}
    rejected = rejection_checks(scoped_events, identifier, foreign_parent, target, child,
                                before, v.execution_counts(), scoped_calls)
    evidence['postRestartNegativeControl'] = {'checks': rejected, 'events': scan['events'], 'rdcCalls': calls}
    return new_pid, all(rejected.values())


def run(s, v, output, case='approvalRdcDownAfterAllow'):
    v.IDENTITY_MODE = 'real'
    headers = v.identity_headers()
    token = headers['x-origin-authorization']
    parent = 'approved-exec-' + str(uuid.uuid4())
    observer = 'http://127.0.0.1:18097'
    evidence = {'case': case, 'passed': False, 'authControls': []}
    previous = os.environ.get('FEAT096_EXPECTED_AUTHORIZATION')
    os.environ['FEAT096_EXPECTED_AUTHORIZATION'] = token
    configured, fault_owned = [], False
    try:
        initial = v.rdc_observations()
        if any(r.get('transportFault') or r.get('responseGate') or r.get('heldResponses') for r in initial.values()):
            raise ValueError('Another transport control is active')
        relay_pid, ttl = verified_ttl(s, False)
        if case == 'approvalRelayRestart' and ttl < 600:
            raise ValueError('Restart scenario requires approval TTL >=600 seconds')
        evidence.update(relayPid=relay_pid, approvalTtlSeconds=ttl)
        started = time.monotonic()
        for port in (18097, 18098):
            url = f'http://127.0.0.1:{port}/_demo/expected-authorization'
            configured.append(url)
            status, body = v.request(url, {}, headers)
            if status != 200 or body.get('configured') is not True:
                raise ValueError('Token equality observation unavailable')
        approved, routes = {}, {}
        before = v.execution_counts()
        for target in s.TARGETS:
            routes[target] = s.route(target)
            checkpoint, rpc_before = s.broker('checkpoint'), v.rdc_observations()
            message = s.inject_message('AUTH', parent, target, routes[target],
                **({'queue_id':0} if case=='approvalRelayRestart' else {}))['messageId']
            deadline = time.monotonic() + 20
            while True:
                scan = s.broker('scan', checkpoint=checkpoint)
                if scan.get('complete') is not True:
                    raise ValueError('AUTH observation incomplete')
                verdicts = [e for e in scan['events'] if e.get('eventType') == 'A2A_AUTH_VERDICT'
                            and e.get('correlationId') == message]
                if verdicts or time.monotonic() >= deadline:
                    break
                time.sleep(.2)
            calls = v.rdc_delta(rpc_before, v.rdc_observations())
            permissions = [e for e in calls['relay'] if e['path'].endswith('/invocations:check')
                           and message in e.get('correlation', {}).values()]
            requests = [e for e in scan['events'] if e['topic'].endswith('_req')]
            valid = (bool(verdicts) and all(e.get('allowed') is True for e in verdicts)
                and len(permissions) == 1 and actual_allow(permissions[0], target)
                and permissions[0].get('authorizationMatchesExpected') is True
                and bool(requests) and all(e.get('phase') == 'AUTH'
                    and e.get('messageId') == message and e.get('correlationId') == message
                    and e.get('eventType') == 'A2A_CALL_AUTH_REQUEST'
                    and e.get('parentInvocationId') == parent and e.get('childInvocationId') == message
                    and e.get('targetServiceId') == target and e.get('authorizationMatchesExpected') is True
                    and e.get('authorizationAbsentFromPayload') is True
                    for e in requests)
                and not any(e['topic'].endswith('_deliver') for e in scan['events']))
            evidence['authControls'].append({'target': target, 'valid': valid,
                                            'events': scan['events'], 'rdcCalls': calls})
            if not valid:
                raise ValueError('Real AUTH approval prerequisite failed')
            approved[target] = message
        after_auth = v.execution_counts()
        if not all(before[t]['processId'] == after_auth[t]['processId']
                   and before[t]['invoked'] == after_auth[t]['invoked']
                   and before[t]['injectedFailures'] == after_auth[t]['injectedFailures'] for t in before):
            raise ValueError('Business executed during AUTH prerequisite')
        checkpoint = s.broker('checkpoint')
        if case == 'approvalRelayRestart':
            # Observe committed AUTH offsets before stopping the consumer. Seeing
            # a verdict alone does not establish that the original request ACK
            # has completed; an immediate kill may legitimately redeliver AUTH.
            from deployment_controls import LocalControls
            local=LocalControls(v)
            original=[e for row in evidence['authControls'] for e in row['events']
                if e['topic'].endswith('_req') and e.get('parentInvocationId')==parent]
            commit_deadline=time.monotonic()+30
            while True:
                offsets=local.call('consumerOffsets',{'topic':'ascend_bus_a2a_req','group':'feat096-relay'})
                committed=all(any(q['queue']==e['queue'] and q['consumerOffset']>e['offset']
                    for q in offsets['queues']) for e in original)
                if committed or time.monotonic()>commit_deadline:break
                time.sleep(.5)
            evidence['originalAuthCommittedBeforeRestart']=committed
            if not committed:raise ValueError('Original AUTH broker commits required before restart')
            relay_pid, negative_ok = restart_relay(s, v, parent, s.TARGETS[0], routes[s.TARGETS[0]],
                                                   approved[s.TARGETS[0]], relay_pid, ttl, evidence)
            if not negative_ok:
                return  # Retained product assertion failure; never credit bypass as recovery.
            checkpoint = s.broker('checkpoint')
            current = v.rdc_observations()
            expiry = time.time() + min(40, ttl - (time.monotonic() - started))
        else:
            fault_owned = True
            status, body = v.request(observer + '/_demo/transport-fault', {'id': parent, 'mode': 'disconnect'})
            if status != 200 or body.get('configured') is not True:
                raise ValueError('Cannot acquire Relay permission connection fault')
            canary = parent + '-fault-canary'
            canary_start = v.rdc_observations()
            try:
                v.request(observer + '/v2/authorization/invocations:check', {
                    'requestId': canary, 'conversationId': parent, 'callerAgentId': 'travel-mainplan',
                    'targetAgentIds': [s.TARGETS[0]], 'operation': 'SendMessage'}, headers)
            except (URLError, RemoteDisconnected, ConnectionError):
                pass  # Only observer evidence below can prove the intended fault.
            current = v.rdc_observations()
            hits = [e for e in v.rdc_delta(canary_start, current)['relay']
                    if e.get('faultId') == parent and e.get('correlation', {}).get('requestId') == canary]
            evidence['faultCanary'] = hits
            if (len(hits) != 1 or hits[0].get('upstreamContacted') is not False
                    or hits[0].get('faultMode') != 'disconnect'
                    or hits[0].get('authorizationMatchesExpected') is not True):
                raise ValueError('Permission connection fault was not verified')
            fault = current['relay']['transportFault']
            expiry = fault.get('expiresAt', 0)
        rpc_before = current
        # Independent producer processes fit inside the bounded real fault lease.
        with concurrent.futures.ThreadPoolExecutor(max_workers=3) as pool:
            futures = {target: pool.submit(s.inject_message, 'EXEC', parent, target, routes[target],
                child=approved[target], correlation_id=approved[target]) for target in s.TARGETS}
            sent = {target: future.result(timeout=30)['messageId'] for target, future in futures.items()}
        deadline = min(time.time() + 25, expiry - 2)
        while True:
            scan = s.broker('scan', checkpoint=checkpoint)
            if scan.get('complete') is not True:
                raise ValueError('EXEC observation incomplete')
            current = v.rdc_observations()
            calls = v.rdc_delta(rpc_before, current)
            checks = exec_checks(scan['events'], parent, approved, sent, calls)
            if all(checks.values()) or time.time() >= deadline:
                break
            time.sleep(.2)
        if (time.time() >= expiry or (case != 'approvalRelayRestart'
                and current['relay'].get('transportFault', {}).get('id') != parent)
                or s.lifecycle_driver.owned('relay') != relay_pid or time.monotonic() - started >= ttl):
            raise ValueError('Required same-Relay approval/fault window expired')
        checks['calleeChannelNotFaulted'] = not current['callee'].get('transportFault')
        evidence.update(checks=checks, passed=all(checks.values()), events=scan['events'],
                        rdcCalls=calls, approvedChildren=approved, execMessages=sent,
                        executionBefore=before, executionAfter=v.execution_counts(),
                        observationWindowExpiresAt=expiry, observedAt=time.time())
    except Exception as error:
        evidence.update(passed=False, fixtureErrorType=type(error).__name__,
                        fixtureError='Approval or connection-fault prerequisite/observation failed')
        raise
    finally:
        failures = []
        if fault_owned:
            try:
                status, _ = v.request(observer + '/_demo/transport-fault', {'id': parent, 'mode': 'clear'})
                if status != 200:
                    failures.append('fault')
            except (OSError, ValueError):
                failures.append('fault')
        for url in configured:
            try:
                status, body = v.request(url, {})
                if status != 200 or body.get('configured') is not False:
                    failures.append('token-comparison')
            except (OSError, ValueError):
                failures.append('token-comparison')
        if previous is None:
            os.environ.pop('FEAT096_EXPECTED_AUTHORIZATION', None)
        else:
            os.environ['FEAT096_EXPECTED_AUTHORIZATION'] = previous
        if failures:
            evidence.update(passed=False, fixtureError='Owned observer cleanup failed', cleanup=failures)
        save_safe(output, evidence, token)
        if failures:
            raise RuntimeError('Owned observer cleanup required')
