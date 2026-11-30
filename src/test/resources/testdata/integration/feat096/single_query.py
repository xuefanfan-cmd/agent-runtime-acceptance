"""Query original single-call identifiers through the real persistent query API.

Never turn the demo's process-local future into a durable result. The current
single API returns no persistent handle, so record that contract failure and
also try the exact original Broker identifiers for diagnostic corroboration.
"""
from urllib.parse import quote


def observe(v, submitted, events):
    records = [e for e in events if e['topic'].endswith('_req')]
    ids = list(dict.fromkeys([submitted['observationId']] + [e[k] for e in records
        for k in ('parentInvocationId', 'childInvocationId', 'correlationId') if e.get(k)]))
    attempts = []
    for identifier in ids:
        status, result = v.request('http://127.0.0.1:18191/demo/batches/' + quote(identifier, safe=''))
        attempts.append({'identifier': identifier, 'httpStatus': status, 'productQuery': result})
    matches = [a for a in attempts if a['httpStatus'] == 200 and a['productQuery']]
    return {'attempts': attempts, 'persistentHandleReturned': bool(submitted.get('queryUrl')),
            'httpStatus': matches[0]['httpStatus'] if matches else 404,
            'productQuery': matches[0]['productQuery'] if matches else {}}
