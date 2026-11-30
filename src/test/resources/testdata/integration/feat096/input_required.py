"""Feature SC-05/A3/A15: real missing-date interruption is not batch success."""
import time
import uuid

from journey import query_invariants, save_safe, task_evidence, running_task_witnesses


def actual_window(tasks, targets):
    expected = dict(zip(targets, ['TASK_STATE_COMPLETED', 'TASK_STATE_INPUT_REQUIRED', 'TASK_STATE_WORKING']))
    return (len(tasks) == 3 and {t['target'] for t in tasks} == set(targets)
            and all(t['task'].get('id') == t['requestedTaskId']
                    and t['task'].get('status', {}).get('state') == expected[t['target']] for t in tasks))


def waiting_checks(samples, parent, targets, originals, events, before, after):
    associations = [(c.get('targetAgentId'), c.get('childInvocationId'))
                    for c in originals]
    expected = ['COMPLETED', 'INPUT_REQUIRED', 'WORKING']
    return {
        'realTasksRemainInOriginalWaitingWindow': bool(samples) and all(
            actual_window(row['tasks'], targets) for row in samples),
        'originalOrderedChildrenRemainWaiting': len(samples) >= 3 and all(
            row['httpStatus'] == 200 and query_invariants(row['query'], parent, targets)
            and row['query'].get('lifecycle') == 'ACTIVE' and row['query'].get('outcome') == 'PENDING'
            and [c.get('runtimeState') for c in row['query'].get('childResults', [])] == expected
            and [(c.get('targetAgentId'), c.get('childInvocationId'))
                 for c in row['query'].get('childResults', [])] == associations for row in samples),
        'noAutomaticResubmission': not any(e['topic'].endswith(('_req', '_deliver')) for e in events),
        'noRepeatedBusinessOrInjectedFailure': set(before) == set(after) == set(targets) and all(
            before[t]['processId'] == after[t]['processId']
            and before[t]['invoked'] == after[t]['invoked']
            and before[t]['injectedFailures'] == after[t]['injectedFailures']
            and before[t]['holdTimeouts'] == after[t]['holdTimeouts'] for t in targets),
    }


def run(s, v, output):
    v.IDENTITY_MODE = 'real'
    headers = v.identity_headers()
    token = headers['x-origin-authorization']
    # B/C/D describe positions, not fixed business roles. Shared input deliberately
    # omits departure date: hotel has documented defaults; trip's real tool interrupts.
    targets = ['travel-hotel', 'travel-trip', 'travel-hotel-alt']
    owner = 'input-required-' + str(uuid.uuid4())
    held = targets[2]
    owned = False
    evidence = {'case': 'stateInputRequired', 'passed': False, 'requirement': 'Feature SC-05/A3/A15'}

    def control(action):
        status, value = v.request(f'http://127.0.0.1:{s.PORTS[held]}/demo/execution/control',
                                  {'id': owner, 'action': action})
        if status != 200 or value.get('controlId') not in (owner, ''):
            raise ValueError('Owned D hold unavailable')
        return value

    try:
        initial = v.execution_counts()
        if set(initial) != set(targets) or any(not c.get('controlsEnabled') or c.get('controlId')
                or c.get('waiting') or c.get('failExecution') or c.get('delayMillis') for c in initial.values()):
            raise ValueError('Idle leaves required')
        owned = True
        control('hold')
        start = s.broker('checkpoint')
        status, submitted = v.request('http://127.0.0.1:18191/demo/batches', {
            'targets': [{'agentId': t} for t in targets], 'stream': False, 'timeoutMillis': 120000,
            'contextId': owner, 'input': '我从深圳去北京出差，差标每晚800元、至少4星。'
            '出发日期尚未确定，行程规划请通过补充输入工具询问日期，不要编造。'
            '行程智能体必须真正调用已注册的request_user_input工具：在工具调用通道中传入'
            'follow_up_message和missing_fields，不能把调用写成JSON文本、代码块或XML，也不能直接文字回答。'
            '酒店查询请按酒店服务的默认入住日期查询本地库存，无需预订。'}, headers)
        evidence['submission'] = submitted
        if status != 202:
            raise ValueError('Real batch submission prerequisite failed')
        parent = submitted['parentInvocationId']
        url = 'http://127.0.0.1:18191/demo/batches/' + parent
        # This is a fixture window, not a product completion SLA. Leave time
        # for the real hotel LLM to finish within the original 120s task budget.
        deadline = time.monotonic() + 105
        tasks, query = [], {}
        while time.monotonic() < deadline:
            code, query = v.request(url)
            scan = s.broker('scan', checkpoint=start)
            if scan.get('complete') is not True:
                raise ValueError('Incomplete original Task interval')
            children = running_task_witnesses(s, scan['events'], parent, targets)
            evidence['independentTaskWitnesses'] = children
            if code == 200 and len(children) == 3 and all(c.get('runtimeTaskId') for c in children):
                tasks = task_evidence(s, v, children, headers)
                if actual_window(tasks, targets):
                    break
            _, observed = v.request('http://127.0.0.1:18191' + submitted['observationUrl'])
            if observed.get('failure'):
                break
            time.sleep(.3)
        counts = v.execution_counts()
        evidence.update(initialQuery=query, initialTasks=tasks)
        if not actual_window(tasks, targets) or counts[held].get('waiting') != 1:
            raise ValueError('Real completed/input-required/working window not reached')
        originals = children
        checkpoint = s.broker('checkpoint')
        samples = []
        evidence['samples'] = samples
        deadline = time.monotonic() + 6
        while time.monotonic() < deadline:
            code, query = v.request(url)
            tasks = task_evidence(s, v, originals, headers)
            samples.append({'httpStatus': code, 'query': query, 'tasks': tasks})
            time.sleep(.3)
        scan = s.broker('scan', checkpoint=checkpoint)
        after = v.execution_counts()
        if scan.get('complete') is not True:
            raise ValueError('Waiting Broker interval incomplete')
        if (after[held].get('waiting') != 1 or any(initial[t]['processId'] != after[t]['processId']
                or initial[t]['holdTimeouts'] != after[t]['holdTimeouts'] for t in targets)):
            raise ValueError('Process or hold prerequisite lost')
        checks = waiting_checks(samples, parent, targets, originals, scan['events'], counts, after)
        evidence.update(checks=checks, passed=all(checks.values()), events=scan['events'],
                        executionBefore=counts, executionAfter=after)
    except Exception as error:
        evidence.update(passed=False, fixtureErrorType=type(error).__name__,
                        fixtureError='Real input-required prerequisite or observation unavailable')
        raise
    finally:
        try:
            if owned:
                control('release')
                deadline = time.monotonic() + 4
                while time.monotonic() < deadline and v.execution_counts()[held].get('waiting'):
                    time.sleep(.1)
                value = control('reset')
                if value.get('controlId') or value.get('waiting'):
                    raise ValueError('D hold cleanup incomplete')
        except Exception:
            evidence.update(passed=False, cleanupError=True)
            raise
        finally:
            save_safe(output, evidence, token)
