"""Local stop while actual AUTH is pending and all business EXEC remains unsent."""
import os
import time
import uuid
from journey import save_safe


def run(s, v, output):
    # A17 is local cancellation: no permission baseline is needed before AUTH resolves.
    from full_stack import lifecycle
    from health_lost import paused_owned_process
    from pathlib import Path
    driver = lifecycle(Path(s.__file__).resolve().parents[1])
    v.IDENTITY_MODE = 'unissued'
    headers = v.identity_headers()
    token = headers['x-origin-authorization']
    targets = list(s.TARGETS)
    evidence = {'case': 'stopUnsent', 'passed': False,
                'variant': 'AUTH in real Broker; owned Relay paused; all EXEC unsent',
                'identityMode': 'unissued; no allow claimed'}
    old_expected = os.environ.get('FEAT096_EXPECTED_AUTHORIZATION')
    os.environ['FEAT096_EXPECTED_AUTHORIZATION'] = token
    try:
        for target in targets:
            s.route(target)
        before, rpc_before = v.execution_counts(), v.rdc_observations()
        checkpoint = s.broker('checkpoint')
        with paused_owned_process(driver, 'relay', evidence):
            status, submitted = v.request('http://127.0.0.1:18191/demo/batches', {
                'targets': [{'agentId': t} for t in targets], 'input': v.INPUT,
                'contextId': 'stop-' + str(uuid.uuid4()), 'stream': False,
                'timeoutMillis': 60000}, headers)
            evidence['submission'] = submitted
            if status != 202:
                raise ValueError('Submission failed')
            parent = submitted['parentInvocationId']
            base = 'http://127.0.0.1:18191/demo/batches/' + parent
            observation_url = 'http://127.0.0.1:18191' + submitted['observationUrl']
            deadline = time.monotonic() + 12
            while time.monotonic() < deadline:
                status, original = v.request(base)
                if status == 200 and len(original.get('childResults', [])) == 3:
                    break
                time.sleep(.1)
            scan = s.broker('scan', checkpoint=checkpoint)
            if scan.get('complete') is not True:
                raise ValueError('Pre-stop Broker scan incomplete')
            auth = [e for e in scan['events'] if e['topic'].endswith('_req')]
            unique = {e.get('messageId'): e for e in auth}
            _, observation = v.request(observation_url)
            children = original.get('childResults', [])
            # Check eventType: issue2 drops the independent phase field on the wire.
            # No EXEC event, delivery or verdict may exist in this stopped-Relay interval.
            ready = (status == 200 and len(children) == 3 and len(unique) == 3
                and {e.get('targetServiceId') for e in unique.values()} == set(targets)
                and all(e.get('eventType') == 'A2A_CALL_AUTH_REQUEST'
                        and e.get('parentInvocationId') == parent for e in unique.values())
                and not any(e['topic'].endswith('_deliver') or e.get('eventType') == 'A2A_AUTH_VERDICT'
                            for e in scan['events'])
                and not observation.get('finished')
                and all(not c.get('runtimeTaskId') and c.get('runtimeState') not in
                        {'FAILED', 'REJECTED', 'COMPLETED', 'CANCELED'} for c in children))
            evidence.update(originalQuery=original, preStopEvents=scan['events'],
                            definitelyUnsentWindow=ready)
            if not ready:
                raise ValueError('Original pending children and unsent EXEC window not proven')
            rpc_at_stop = v.rdc_observations()
            stop_status, stopped = v.request(base + '/stop-not-started', {})
            snapshots = []
            for _ in range(3):
                query_status, q = v.request(base)
                if query_status != 200:
                    raise ValueError('Product query unavailable after stop')
                snapshots.append(q)
                time.sleep(.2)
            evidence.update(stopHttpStatus=stop_status, stopResponse=stopped,
                            snapshotsWhileRelayPaused=list(snapshots))
            paused_calls = v.rdc_delta(rpc_at_stop, v.rdc_observations())
        # Real delayed verdict is released by resuming Relay; it is not a fabricated allow.
        deadline = time.monotonic() + 15
        while time.monotonic() < deadline:
            _, observation = v.request(observation_url)
            if observation.get('finished'):
                break
            time.sleep(.2)
        query_status, final = v.request(base)
        scan = s.broker('scan', checkpoint=checkpoint)
        if query_status != 200 or scan.get('complete') is not True:
            raise ValueError('Post-resume public observations unavailable')
        snapshots.append(final)
        old = {c['childInvocationId']: c for c in children}
        def canceled(q):
            rows = q.get('childResults', [])
            return (q.get('parentInvocationId') == parent and len(rows) == 3
                and {c.get('childInvocationId') for c in rows} == set(old)
                and all(c.get('targetAgentId') == old[c['childInvocationId']]['targetAgentId']
                    and c.get('runtimeState') == 'CANCELED' and not c.get('runtimeTaskId') for c in rows))
        calls = v.rdc_delta(rpc_at_stop, v.rdc_observations())
        original_correlations = {e['correlationId'] for e in unique.values()}
        permission = [e for e in calls['relay'] if e['path'].endswith('/invocations:check')]
        permission_ids = [e.get('correlation', {}).get('conversationId') for e in permission]
        after = v.execution_counts()
        requests = [e for e in scan['events'] if e['topic'].endswith('_req')]
        checks = {
            'stopAccepted': stop_status == 200,
            'allUnsentChildrenCanceledAndRemainCanceled': all(canceled(q) for q in snapshots),
            'noAdditionalRequest': all(e.get('messageId') in unique for e in requests),
            'zeroDelivery': not any(e['topic'].endswith('_deliver') for e in scan['events']),
            'zeroInvoke': all(before[t]['processId'] == after[t]['processId']
                and before[t]['invoked'] == after[t]['invoked'] for t in targets),
            # Resuming Relay processes AUTH messages sent before stop. Those are
            # original work, not permission checks caused by the local stop.
            'noAdditionalPermissionCheck': not any(e['path'].endswith('/invocations:check')
                for rows in paused_calls.values() for e in rows)
                and not any(e['path'].endswith('/invocations:check')
                    for role in ('caller', 'callee') for e in calls[role])
                and set(permission_ids).issubset(original_correlations)
                and len(permission_ids) == len(set(permission_ids)),
            'relayResumed': driver.ready('relay'),
        }
        evidence.update(checks=checks, passed=all(checks.values()), finalQuery=final,
                        finalObservation=observation, events=scan['events'], callsAfterStop=calls,
                        callsWhileRelayPaused=paused_calls)
    finally:
        if old_expected is None:
            os.environ.pop('FEAT096_EXPECTED_AUTHORIZATION', None)
        else:
            os.environ['FEAT096_EXPECTED_AUTHORIZATION'] = old_expected
        save_safe(output, evidence, token)
