"""Feature A3/A4/A15/A17: observe real business state with bounded business execution gates."""
import time
import uuid

from journey import checked_requests, phase_shape, query_invariants, save_safe, task_evidence, running_task_witnesses

CASES = {'stateWorking', 'statePartialFailure', 'stateArrivalOrder', 'stopSent'}


def require_window(reached, evidence, name, query, counts):
    """A missed setup window is an observation error, never the target Oracle."""
    evidence.setdefault('windows', {})[name] = {
        'reached': bool(reached), 'query': query, 'executionCounts': counts}
    if not reached:
        evidence['windowNotReached'] = name
        raise ValueError('Required real Task window not reached')


def original_dispatch_only(events, parent, targets):
    # The fixture owns an idle interval: do not filter away a corrupted/new
    # parent. Same-message retransmission is not an additional business request.
    requests = [e for e in events if e['topic'].endswith('_req')]
    shape, counts, unique = phase_shape(requests, len(targets), targets)
    return (shape and all(e.get('parentInvocationId') == parent for e in requests)
            and len({e.get('childInvocationId') for e in unique
                     if e.get('childInvocationId')}) == len(targets)
            and all(len({e.get('childInvocationId') for e in unique
                         if e.get('targetServiceId') == target}) == 1 for target in targets)), counts


def run_state(s, v, case, output):
    v.IDENTITY_MODE = 'real'
    headers = v.identity_headers()
    token = headers['x-origin-authorization']
    targets = list(s.TARGETS)
    control_id = 'state-' + str(uuid.uuid4())
    controls, snapshots = [], []
    evidence = {'case': case, 'passed': False, 'snapshots': snapshots}

    def command(target, action):
        status, value = v.request(f'http://127.0.0.1:{s.PORTS[target]}/demo/execution/control',
                                  {'id': control_id, 'action': action})
        if status != 200 or value.get('controlId') not in (control_id, ''):
            raise ValueError('Business control unavailable: ' + target + '/' + action)
        return value

    def sample(parent):
        status, query = v.request('http://127.0.0.1:18191/demo/batches/' + parent)
        if status == 200:
            if not snapshots or snapshots[-1]['query'] != query:
                snapshots.append({'observedMillis': int(time.time() * 1000), 'query': query})
            return query
        if status != 404:
            raise ValueError('Product query unavailable')
        return {}

    def states(query):
        return {c.get('targetAgentId'): c.get('runtimeState') for c in query.get('childResults', [])}

    def wait_for(parent, condition, deadline):
        query = {}
        while time.monotonic() < deadline:
            query = sample(parent)
            if condition(query):
                return query
            time.sleep(.4)
        return query

    def wait_actual(parent, expected, deadline):
        rows, tasks, query = [], [], {}
        while time.monotonic() < deadline:
            query = sample(parent)
            scan = s.broker('scan', checkpoint=checkpoint)
            if scan.get('complete') is not True:
                raise ValueError('Incomplete original Task observation')
            rows = running_task_witnesses(s, scan['events'], parent, targets)
            tasks = task_evidence(s, v, rows, headers) if rows else []
            evidence.update(independentTaskWitnesses=rows, actualTaskWindow=tasks)
            actual_states = {item['target']: item['task'].get('status', {}).get('state') for item in tasks
                             if item['task'].get('id') == item['requestedTaskId']}
            if actual_states == {t:'TASK_STATE_'+state for t,state in expected.items()}:
                if case in {'stateWorking', 'stateArrivalOrder'}:
                    # The first query predates the Broker scan and independent
                    # Task RPCs. Re-sample the asynchronous projection after the
                    # actual state is witnessed, while owned gates remain held.
                    query = wait_for(parent, lambda q: states(q) == expected,
                                     time.monotonic() + 5)
                return query, rows, tasks, True
            time.sleep(.4)
        return query, rows, tasks, False

    try:
        before = v.execution_counts()
        if set(before) != set(targets) or any(not c.get('controlsEnabled') or c.get('controlId') or c.get('waiting')
               or c.get('delayMillis') or c.get('failExecution') for c in before.values()):
            raise ValueError('Enable DEMO_TEST_CONTROLS=true on idle leaves; clear other business faults')
        held = (targets if case == 'stopSent' else targets[1:] if case == 'stateWorking'
                else targets[:2] if case == 'stateArrivalOrder' else [])
        for target in held:
            controls.append(target)
            command(target, 'hold')
        if case == 'statePartialFailure':
            controls.append(targets[1])
            command(targets[1], 'fail')
        checkpoint = s.broker('checkpoint')
        status, submission = v.request('http://127.0.0.1:18191/demo/batches', {
            'targets': [{'agentId': t} for t in targets],
            # Arrival-order checks require two real model completions inside the
            # owned 90-second hold. Keep the business real but bound its work;
            # the oracle concerns ordering, not itinerary/tool output.
            'input': ('请用一句话给出从深圳到北京出差的建议，无需查询工具。'
                      if case == 'stateArrivalOrder' else v.INPUT),
            'contextId': control_id, 'stream': False, 'timeoutMillis': 120000}, headers)
        evidence.update(httpStatus=status, submission=submission)
        if status != 202:
            save_safe(output, evidence, token)
            return
        parent = submission['parentInvocationId']
        deadline = time.monotonic() + 75
        checks = {}
        expected = {t: 'COMPLETED' for t in targets}
        if case == 'stopSent':
            pending, witnesses, initial_tasks, ready = wait_actual(parent, {t:'WORKING' for t in targets}, deadline)
            counts = v.execution_counts()
            reached = ready and all(counts[t].get('waiting') == 1 for t in targets)
            checks['allMembersAlreadyRunning'] = reached
            require_window(reached, evidence, 'allMembersAlreadyRunning', pending, counts)
            if reached:
                checks['realTasksWorkingBeforeStop'] = all(
                    item['task'].get('id') == item['requestedTaskId']
                    and item['task'].get('status', {}).get('state') == 'TASK_STATE_WORKING'
                    for item in initial_tasks)
                evidence['actualTasksBeforeStop'] = initial_tasks
                require_window(checks['realTasksWorkingBeforeStop'], evidence,
                               'actualTasksWorkingBeforeStop', pending, counts)
                stop_checkpoint = s.broker('checkpoint')
                rpc_before_stop = v.rdc_observations()
                stop_status, stopped = v.request('http://127.0.0.1:18191/demo/batches/' + parent
                                                + '/stop-not-started', {})
                stopped_query = sample(parent)
                stop_scan = s.broker('scan', checkpoint=stop_checkpoint)
                if stop_scan.get('complete') is not True:
                    raise ValueError('Incomplete stop observation interval')
                rpc_after_stop = v.rdc_observations()
                stop_rpc = v.rdc_delta(rpc_before_stop, rpc_after_stop)
                checks['stopAccepted'] = stop_status == 200
                checks['noNewBusRequestFromStop'] = not any(e['topic'].endswith('_req') for e in stop_scan['events'])
                evidence['noNewPermissionRpcFromStop'] = not any(
                    e['path'].endswith('/invocations:check') for role in stop_rpc.values() for e in role)
                checks['sentMembersStillWorking'] = (states(stopped_query) == {t: 'WORKING' for t in targets}
                    and stopped_query.get('lifecycle') == 'ACTIVE' and stopped_query.get('outcome') == 'PENDING')
                actual_after_stop = task_evidence(s, v, witnesses, headers)
                evidence['actualTasksImmediatelyAfterStop'] = actual_after_stop
                checks['actualSentTasksNotCanceled'] = all(item['task'].get('status', {}).get('state')
                    == 'TASK_STATE_WORKING' for item in actual_after_stop)
                checks['stopPreservesChildIds'] = {
                    (c.get('targetAgentId'), c.get('childInvocationId'))
                    for c in stopped_query.get('childResults', [])} == {
                    (c.get('targetAgentId'), c.get('childInvocationId'))
                    for c in witnesses}
                evidence.update(stopResponse=stopped, stoppedQuery=stopped_query,
                                stopIntervalEvents=stop_scan['events'], stopIntervalRdc=stop_rpc,
                                actualTasksBeforeStop=initial_tasks)
            for target in held:
                command(target, 'release')
            final, final_witnesses, actual, completed = wait_actual(parent, expected, time.monotonic() + 240)
            if completed:
                # Re-read after the actual Tasks complete; the previous sample
                # predates the independent observation and may be legitimately stale.
                final = wait_for(parent, lambda q: q.get('lifecycle') == 'SETTLED',
                                 time.monotonic() + 30)
            checks['sentBusinessStillCompletes'] = (states(final) == expected and final.get('lifecycle') == 'SETTLED'
                                                    and final.get('outcome') == 'ALL_SUCCEEDED')
            checks['actualSentBusinessCompletes'] = completed
            if completed:
                evidence['actualTasksAfterStop'] = actual
                checks['realTasksCompleteWithoutCancel'] = all(
                    item['task'].get('id') == item['requestedTaskId']
                    and item['task'].get('status', {}).get('state') == 'TASK_STATE_COMPLETED' for item in actual)
                checks['originalTasksRetainedAfterStop'] = {
                    (c.get('targetAgentId'), c.get('childInvocationId'), c.get('runtimeTaskId'))
                    for c in final['childResults']} == {
                    (c.get('targetAgentId'), c.get('childInvocationId'), c.get('runtimeTaskId'))
                    for c in witnesses}
        elif case == 'statePartialFailure':
            expected[targets[1]] = 'FAILED'
            final = wait_for(parent, lambda q: states(q) == expected, deadline)
            observation_status, immediate = v.request(
                'http://127.0.0.1:18191' + submission['observationUrl'])
            evidence.update(immediateObservationStatus=observation_status,
                            immediateObservation=immediate)
            checks['exactTerminalStates'] = states(final) == expected
            checks['partialFailureSummary'] = final.get('lifecycle') == 'SETTLED' and final.get('outcome') == 'PARTIAL_FAILURE'
            if checks['exactTerminalStates']:
                tasks = task_evidence(s, v, final['childResults'], headers)
                evidence['actualTasks'] = tasks
                checks['realTaskStates'] = all(item['task'].get('id') == item['requestedTaskId']
                    and item['task'].get('status', {}).get('state') == 'TASK_STATE_' + expected[item['target']]
                    for item in tasks)
        else:
            first = targets[0] if case == 'stateWorking' else targets[2]
            window = {t:'WORKING' if t in held else 'COMPLETED' for t in targets}
            pending, witnesses, actual_working, ready = wait_actual(parent, window, deadline)
            counts = v.execution_counts()
            reached = ready and all(counts[t].get('waiting') == 1 for t in held)
            checks['queryReflectsActualWorkingWindow'] = states(pending) == window
            checks['workingWindowReached'] = reached
            checks['workingParentRemainsActive'] = pending.get('lifecycle') == 'ACTIVE' and pending.get('outcome') == 'PENDING'
            require_window(reached, evidence, 'workingWindow', pending, counts)
            if not reached:
                # Keep failure evidence; do not call a missed window a passing state test.
                evidence['windowNotReached'] = True
            else:
                evidence['actualWorkingTasks'] = actual_working
                checks['realWorkingTasks'] = all(item['task'].get('id') == item['requestedTaskId']
                    and item['task'].get('status', {}).get('state') ==
                    ('TASK_STATE_COMPLETED' if item['target'] == first else 'TASK_STATE_WORKING')
                    for item in evidence['actualWorkingTasks'])
                require_window(checks['realWorkingTasks'], evidence, 'actualWorkingTasks', pending, counts)
            if case == 'stateArrivalOrder' and reached:
                command(targets[0], 'release')
                middle, _, _, middle_ready = wait_actual(parent,
                    {t:'WORKING' if t == targets[1] else 'COMPLETED' for t in targets},
                    min(deadline + 10, time.monotonic() + 60))
                checks['secondCompletionBeforeThird'] = (states(middle).get(targets[0]) == 'COMPLETED'
                    and states(middle).get(targets[2]) == 'COMPLETED' and states(middle).get(targets[1]) == 'WORKING'
                    and v.execution_counts()[targets[1]].get('waiting') == 1)
                require_window(middle_ready, evidence,
                               'secondCompletionBeforeThird', middle, v.execution_counts())
            for target in held:
                command(target, 'release')
            final = wait_for(parent, lambda q: states(q) == expected, time.monotonic() + 100)
            checks['eventuallyAllSucceeded'] = (states(final) == expected and final.get('lifecycle') == 'SETTLED'
                                                and final.get('outcome') == 'ALL_SUCCEEDED')
        after = v.execution_counts()
        checks['allSnapshotsPreserveMembershipAndTruth'] = bool(snapshots) and all(
            query_invariants(item['query'], parent, targets) for item in snapshots)
        first_children = snapshots[0]['query'].get('childResults', []) if snapshots else []
        associations = {c.get('targetAgentId'): c.get('childInvocationId') for c in first_children}
        checks['stableChildAssociations'] = len(associations) == 3 and all(
            associations.get(child.get('targetAgentId')) == child.get('childInvocationId')
            for item in snapshots for child in item['query'].get('childResults', []))
        checks['noLostProcessOrExpiredGate'] = all(before[t]['processId'] == after[t]['processId']
            and before[t]['holdTimeouts'] == after[t]['holdTimeouts'] for t in targets)
        if not checks['noLostProcessOrExpiredGate']:
            evidence.update(checks=checks, executionBefore=before, executionAfter=after)
            raise ValueError('Business process changed or owned hold expired')
        checks['realBusinessExecuted'] = all(
            (after[t]['injectedFailures'] - before[t]['injectedFailures'] == 1
             and after[t]['invoked'] == before[t]['invoked']) if case == 'statePartialFailure' and t == targets[1]
            else (after[t]['invoked'] - before[t]['invoked'] == 1
                  and after[t]['injectedFailures'] == before[t]['injectedFailures']) for t in targets)
        scan = s.broker('scan', checkpoint=checkpoint)
        if scan.get('complete') is not True:
            raise ValueError('Broker observation incomplete')
        if case == 'stopSent':
            dispatch_ok, phases = original_dispatch_only(scan['events'], parent, targets)
            checks['noAdditionalDispatchAfterStop'] = dispatch_ok
            evidence['distinctRequestPhaseCounts'] = phases
            evidence['physicalRequestCount'] = sum(e['topic'].endswith('_req') for e in scan['events'])
            if reached:
                later_rpc = v.rdc_delta(rpc_before_stop, v.rdc_observations())
                checks['noPermissionRpcThroughCompletion'] = not any(
                    e['path'].endswith('/invocations:check') for role in later_rpc.values() for e in role)
                evidence['rdcAfterStopThroughCompletion'] = later_rpc
        evidence.update(checks=checks, passed=all(checks.values()), finalQuery=final,
                        executionBefore=before, executionAfter=after,
                        requests=checked_requests(scan['events'], parent, None, control_id))
        if case == 'stopSent' and completed and final.get('lifecycle') != 'SETTLED':
            pending_checks = {'sentBusinessStillCompletes', 'originalTasksRetainedAfterStop'}
            evidence['notEvaluatedChecks'] = {key:
                'Projection did not settle within the observation budget; FEAT defines no completion SLA.'
                for key in pending_checks}
            if all(value for key, value in checks.items() if key not in pending_checks):
                evidence.update(status='BLOCKED', blockingReason=
                    'Final asynchronous projection not observed; no FEAT completion SLA is specified.')
        save_safe(output, evidence, token)
    except Exception as error:
        # Record partial observations before classifying fixture/precondition errors.
        # Raw exception messages may contain credentials or response bodies.
        evidence.update(passed=False, fixtureErrorType=type(error).__name__,
                        fixtureError='Observation/precondition failed; see retained sanitized evidence')
        save_safe(output, evidence, token)
        raise
    finally:
        failures = []
        for target in controls:
            try:
                command(target, 'release')
                limit = time.monotonic() + 3
                while time.monotonic() < limit:
                    if not v.execution_counts()[target].get('waiting'):
                        break
                    time.sleep(.1)
                value = command(target, 'reset')
                if value.get('controlId') or value.get('waiting'):
                    failures.append(target)
            except (OSError, ValueError):
                failures.append(target)
        if failures:
            evidence.update(passed=False, fixtureError='Business control cleanup failed', cleanupTargets=failures)
            save_safe(output, evidence, token)
            raise RuntimeError('Owned demo controls require cleanup')
