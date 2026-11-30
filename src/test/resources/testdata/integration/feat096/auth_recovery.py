"""Recover original AUTH records across caller restart before real verdict arrival."""
import time
import uuid
from pathlib import Path

from full_stack import lifecycle
from health_lost import paused_owned_process
from journey import save_safe
from owned_restart import restart


def run(s, v, output):
    demo = Path(s.__file__).resolve().parents[1]
    driver = lifecycle(demo)
    evidence = {'case': 'recoveryAuthPending', 'passed': False, 'transitions': []}
    try:
        for target in s.TARGETS:
            s.route(target)
        v.IDENTITY_MODE = 'unissued'
        before = v.execution_counts()
        checkpoint = s.broker('checkpoint')
        with paused_owned_process(driver, 'relay', evidence):
            status, submitted = v.request('http://127.0.0.1:18191/demo/batches', {
                'targets': [{'agentId': t} for t in s.TARGETS], 'input': v.INPUT,
                'contextId': 'auth-recovery-' + uuid.uuid4().hex,
                'timeoutMillis': 300000, 'stream': False}, v.identity_headers())
            if status != 202:
                raise ValueError('Original batch submission failed')
            evidence['submission'] = submitted
            base = 'http://127.0.0.1:18191' + submitted['queryUrl']
            deadline = time.monotonic() + 12
            while time.monotonic() < deadline:
                status, original = v.request(base)
                if status == 200 and len(original.get('childResults', [])) == 3:
                    break
                time.sleep(.2)
            scan = s.broker('scan', checkpoint=checkpoint)
            requests = [e for e in scan['events'] if e['topic'].endswith('_req')]
            ids = {e.get('correlationId') for e in requests}
            window = (scan.get('complete') is True and len(requests) == 3 and len(ids) == 3
                and status == 200 and len(original.get('childResults', [])) == 3
                and all(e.get('eventType') == 'A2A_CALL_AUTH_REQUEST'
                    and e.get('parentInvocationId') == submitted['parentInvocationId'] for e in requests)
                and not any(e.get('eventType') == 'A2A_AUTH_VERDICT' for e in scan['events']))
            evidence.update(originalQuery=original, preRestartEvents=scan['events'], authWindowProven=window)
            if not window:
                raise ValueError('Original AUTH pending barrier not reached')
            old = driver.owned('mainplan')
            new = restart(driver, demo, 'mainplan', old, evidence['transitions'])
            status, after_restart = v.request(base)
            local, _ = v.request('http://127.0.0.1:18191' + submitted['observationUrl'])
            evidence.update(oldCallerPid=old, newCallerPid=new, queryBeforeVerdicts=after_restart,
                            originalObservationStatus=local)
            if status != 200 or local != 404:
                raise ValueError('Original records must survive while original future is absent')
        deadline = time.monotonic() + 25
        while time.monotonic() < deadline:
            status, recovered = v.request(base)
            if status == 200 and len(recovered.get('childResults', [])) == 3 and all(
                    c.get('runtimeState') in {'FAILED', 'REJECTED'} for c in recovered['childResults']):
                break
            time.sleep(.25)
        scan = s.broker('scan', checkpoint=checkpoint)
        if scan.get('complete') is not True:
            raise ValueError('Final Broker observation incomplete')
        verdicts = [e for e in scan['events'] if e.get('eventType') == 'A2A_AUTH_VERDICT'
                    and e.get('correlationId') in ids]
        after = v.execution_counts()
        expected = {(c['childInvocationId'], c['targetAgentId']) for c in original['childResults']}
        checks = {
            'originalPendingSurvivesRestart': expected == {(c['childInvocationId'], c['targetAgentId'])
                for c in evidence['queryBeforeVerdicts'].get('childResults', [])},
            'realOriginalRejections': len(verdicts) == 3 and all(e.get('allowed') is False for e in verdicts),
            'originalBatchSettles': status == 200 and recovered.get('lifecycle') == 'SETTLED'
                and recovered.get('outcome') == 'NO_SUCCESS' and expected == {
                    (c['childInvocationId'], c['targetAgentId']) for c in recovered.get('childResults', [])}
                and all(c.get('runtimeState') in {'FAILED', 'REJECTED'} for c in recovered['childResults']),
            'noRecreatedAuthOrExec': len([e for e in scan['events'] if e['topic'].endswith('_req')]) == 3
                and not any(e.get('eventType') == 'A2A_CALL_REQUESTED'
                    or e['topic'].endswith('_deliver') for e in scan['events']),
            'zeroInvoke': all(before[t]['processId'] == after[t]['processId']
                and before[t]['invoked'] == after[t]['invoked'] for t in before),
        }
        evidence.update(checks=checks, passed=all(checks.values()), recoveredQuery=recovered, events=scan['events'],
            scope='Original outstanding AUTH recovery with real rejections. Successful allow/EXEC recovery and wire phase correctness are separate cases.')
    finally:
        save_safe(output, evidence, '')
