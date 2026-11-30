"""A1/A13: original public batch query survives a real caller process restart."""
import importlib.util
import json
from pathlib import Path
import time

from journey import completed_task_associations, run_journey, save_safe, task_evidence, broker_task_witnesses
from owned_restart import restart


def run_admission_restart(s, v, output):
    demo = Path(s.__file__).resolve().parents[1]
    spec = importlib.util.spec_from_file_location('feat096_restart_lifecycle', demo / 'scripts/run.py')
    lifecycle = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(lifecycle)
    original_pid = lifecycle.owned('mainplan')
    if not original_pid or not lifecycle.ready('mainplan'):
        raise ValueError('An owned, ready caller is required before restart')
    v.IDENTITY_MODE = 'real'
    headers = v.identity_headers()
    token = headers['x-origin-authorization']
    evidence = {'case': 'storeAdmissionRestart', 'passed': False}
    try:
        # Establish actual accepted, completed work. This does not claim recovery
        # in AUTH/EXEC windows, which have independent scenarios and barriers.
        run_journey(s, v, 'stateAllSucceeded', output)
        baseline = json.loads(output.read_text(encoding='utf-8'))
        evidence['baseline'] = baseline
        parent = baseline['submission']['parentInvocationId']
        witnesses = broker_task_witnesses(baseline.get('events', []), parent, list(s.TARGETS))
        baseline_tasks = task_evidence(s, v, witnesses, headers)
        evidence.update(independentTaskWitnesses=witnesses, actualBaselineTasks=baseline_tasks)
        if len(baseline_tasks) != 3 or not all(t['task'].get('id') == t['requestedTaskId']
                and t['task'].get('status', {}).get('state') == 'TASK_STATE_COMPLETED' for t in baseline_tasks):
            raise ValueError('Completed batch prerequisite failed; restart scenario not entered')
        original = baseline['productQuery']
        parent = original['parentInvocationId']
        checkpoint = s.broker('checkpoint')
        before = v.execution_counts()
        rpc_before = v.rdc_observations()
        transitions = []
        evidence['lifecycle'] = transitions
        restarted_pid = restart(lifecycle, demo, 'mainplan', original_pid, transitions)
        snapshots = []
        deadline = time.monotonic() + 12
        while time.monotonic() < deadline:
            status, query = v.request('http://127.0.0.1:18191/demo/batches/' + parent)
            snapshots.append({'httpStatus': status, 'query': query})
            time.sleep(.5)
        local_status, _ = v.request('http://127.0.0.1:18191' + baseline['submission']['observationUrl'])
        scan = s.broker('scan', checkpoint=checkpoint)
        if scan.get('complete') is not True:
            raise ValueError('Post-restart Broker observation is incomplete')
        after = v.execution_counts()
        calls = v.rdc_delta(rpc_before, v.rdc_observations())
        original_children = original['childResults']
        child_ids = {c['childInvocationId'] for c in original_children}
        requests = [e for e in scan['events'] if e['topic'].endswith('_req')
                    and (e.get('parentInvocationId') == parent or e.get('childInvocationId') in child_ids)]
        checks = {
            'baselineQueryRetainsActualResults': baseline.get('passed') is True,
            'callerActuallyRestarted': bool(restarted_pid) and restarted_pid != original_pid,
            'processLocalObservationGone': local_status == 404,
            'originalDurableQueryUnchanged': bool(snapshots) and all(
                item['httpStatus'] == 200 and item['query'] == original for item in snapshots),
            'noReplayOfCompletedBatch': not requests,
            'noPermissionRecheckForCompletedBatch': not any(
                e['path'].endswith('/invocations:check') for rows in calls.values() for e in rows),
            'noRepeatedBusiness': all(before[t]['processId'] == after[t]['processId']
                and before[t]['invoked'] == after[t]['invoked']
                and before[t]['injectedFailures'] == after[t]['injectedFailures'] for t in before),
        }
        tasks = task_evidence(s, v, witnesses, headers)
        checks['originalCompletedTasksRemainQueryable'] = completed_task_associations(
            original_children, tasks, list(s.TARGETS))
        evidence.update(checks=checks, passed=all(checks.values()), querySnapshots=snapshots,
                        originalCallerPid=original_pid, restartedCallerPid=restarted_pid,
                        actualTasks=tasks, requests=requests, rdcCalls=calls,
                        executionBefore=before, executionAfter=after, observationSeconds=12)
        save_safe(output, evidence, token)
    except Exception as error:
        evidence.update(passed=False, fixtureErrorType=type(error).__name__,
                        fixtureError='Recovery prerequisite, lifecycle or observation failed')
        save_safe(output, evidence, token)
        raise
