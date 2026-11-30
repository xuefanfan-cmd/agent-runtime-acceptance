"""Query filtering against three actual rejected child calls, without requiring model success."""
import time
import uuid
from urllib.parse import urlencode

from journey import save_safe


def run(s, v, output):
    evidence = {'case': 'queryChild', 'passed': False, 'variant': 'real-rejected-children'}
    try:
        targets = list(s.TARGETS)
        for target in targets:
            s.route(target)
        before = v.execution_counts()
        checkpoint = s.broker('checkpoint')
        context = 'query-children-' + uuid.uuid4().hex
        v.IDENTITY_MODE = 'unissued'
        status, submitted = v.request('http://127.0.0.1:18191/demo/batches', {
            'targets': [{'agentId': t} for t in targets], 'input': v.INPUT,
            'contextId': context, 'timeoutMillis': 10000, 'stream': False},
            v.identity_headers())
        if status != 202:
            raise ValueError('Submission did not reach product')
        parent = submitted['parentInvocationId']
        base = 'http://127.0.0.1:18191/demo/batches/' + parent
        deadline = time.monotonic() + 15
        while time.monotonic() < deadline:
            _, observation = v.request('http://127.0.0.1:18191' + submitted['observationUrl'])
            if observation.get('finished'):
                break
            time.sleep(.2)
        scan = s.broker('scan', checkpoint=checkpoint)
        if scan.get('complete') is not True:
            raise ValueError('Broker scan incomplete')
        requests = {e['correlationId']: e for e in scan['events']
                    if e['topic'].endswith('_req') and e.get('parentInvocationId') == parent}
        denied = {e['correlationId'] for e in scan['events']
                  if e.get('eventType') == 'A2A_AUTH_VERDICT' and e.get('allowed') is False
                  and e.get('correlationId') in requests}
        if len(requests) != 3 or set(requests) != denied:
            raise ValueError('Three actual child rejections required')
        status, full = v.request(base)
        if status != 200:
            raise ValueError('Parent product query unavailable')
        child_map = {r.get('childInvocationId'): r for r in full.get('childResults', [])}
        checks = {
            'threeDistinctChildren': len(child_map) == 3 and None not in child_map
                and {r.get('targetAgentId') for r in child_map.values()} == set(targets),
            'parentCorrect': full.get('parentInvocationId') == parent,
        }
        queries = []
        for event in requests.values():
            child = event['childInvocationId']
            status, result = v.request(base + '?' + urlencode({'childInvocationId': child}))
            rows = result.get('childResults', [])
            correct = (status == 200 and result.get('parentInvocationId') == parent
                and len(rows) == 1 and rows[0].get('childInvocationId') == child
                and rows[0].get('targetAgentId') == event['targetServiceId']
                and rows[0].get('runtimeState') in {'FAILED', 'REJECTED'}
                and rows[0].get('resultRef') is None and rows[0] == child_map.get(child))
            queries.append({'child': child, 'httpStatus': status, 'query': result, 'correct': correct})
        checks['allChildrenFilteredAndConsistent'] = all(q['correct'] for q in queries)
        status, unknown = v.request(base + '?' + urlencode({'childInvocationId': 'unknown-' + uuid.uuid4().hex}))
        checks['unknownDoesNotReturnSiblings'] = status == 404
        after = v.execution_counts()
        checks['queryDoesNotExecuteBusiness'] = all(before[t]['processId'] == after[t]['processId']
            and before[t]['invoked'] == after[t]['invoked'] for t in targets)
        evidence.update(checks=checks, passed=all(checks.values()), parentQuery=full,
                        childQueries=queries, unknownStatus=status, events=scan['events'])
    finally:
        save_safe(output, evidence, '')
