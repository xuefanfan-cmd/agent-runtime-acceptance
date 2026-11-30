"""Feature A16 / L2 3.1: registered logical target with zero route candidates."""
import os
import re
import time
import uuid
import json
import urllib.request
from urllib.parse import quote

from journey import save_safe


def empty_candidates(status, body):
    # 404, transport errors and malformed objects are distinct prerequisites.
    return status == 200 and isinstance(body, dict) and body.get('instances') == []


def rejection_checks(observation, events, query_status, query, before, after):
    failure = observation.get('failure') or {}
    return {
        'explicitRouteError': observation.get('finished') is True
            and failure.get('code') == 'ROUTE_NO_CANDIDATES',
        'noBusinessDelivery': not any(e['topic'].endswith('_deliver') for e in events),
        'noExecOrDirect': not any(e['topic'].endswith('_req') and e.get('phase') != 'AUTH' for e in events),
        'noLeafExecution': all(before[t]['processId'] == after[t]['processId']
            and before[t]['invoked'] == after[t]['invoked']
            and before[t]['injectedFailures'] == after[t]['injectedFailures'] for t in before),
        'noReducedSuccessfulBatch': query_status == 404 or (query_status == 200
            and query.get('outcome') != 'ALL_SUCCEEDED'
            and query.get('lifecycle') not in {'ADMITTED', 'DISPATCHING', 'ACTIVE'}
            and not any(c.get('runtimeTaskId') for c in query.get('childResults', []))),
    }


def run(s, v, output):
    evidence = {'case': 'registryNoCandidates', 'passed': False, 'baseline': []}
    token = ''
    try:
        target = os.environ.get('FEAT096_NO_CANDIDATE_AGENT', 'no-route-' + uuid.uuid4().hex)
        if not re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9_-]{0,127}', target) or target in s.TARGETS:
            raise ValueError('Provide a separate registered logical Agent with no instances')
        # A16 requires a real empty discovery result, not a successful IAM decision.
        # The call must fail at discovery before business dispatch.
        v.IDENTITY_MODE = 'unissued'
        headers = v.identity_headers()
        token = headers['x-origin-authorization']
        registry_headers = {'Authorization': 'Bearer ' + os.environ.get('RDC_REGISTRY_TOKEN', 'feat096-local-registry-token'),
                            'X-Tenant-ID': os.environ.get('AGENT_BUS_TENANT', 'feat096')}
        url = 'http://127.0.0.1:18096/v2/agents/' + quote(target, safe='') + '/instances'
        if not os.environ.get('FEAT096_NO_CANDIDATE_AGENT'):
            # Public registration followed by deregistration retains the logical card.
            # No instance remains at submission, and no fake runtime/allow is installed.
            code, registered = v.request(url, {'address': '127.0.0.1', 'port': 18192,
                'endpointPath': '/a2a', 'serviceId': target,
                'agentCardJson': json.dumps({'name': target})}, registry_headers)
            instance = registered.get('instanceId')
            if code not in (200, 201) or not instance:
                raise ValueError('Owned logical target registration failed')
            req = urllib.request.Request(url + '/' + quote(instance, safe=''),
                                         headers=registry_headers, method='DELETE')
            with urllib.request.urlopen(req, timeout=8) as response:
                if response.status != 204:
                    raise ValueError('Owned instance deregistration failed')
            evidence['ownedSetup'] = {'target': target, 'instanceRemoved': True}
        status, body = v.request(url, headers=registry_headers)
        evidence['candidateBefore'] = {'httpStatus': status, 'emptyCandidates': empty_candidates(status, body)}
        if not empty_candidates(status, body):
            raise ValueError('Require real RDC 200 with empty instances; 404 is not equivalent')
        # Isolate the empty route from sibling AUTH failures (tracked separately).
        # A16 has no mandatory target count; the full demo topology remains up.
        targets = [target]
        context = 'no-candidates-' + str(uuid.uuid4())
        for item in targets:
            if item != target:
                s.route(item)  # The other two targets must remain routable.
        checkpoint, before = s.broker('checkpoint'), v.execution_counts()
        status, submitted = v.request('http://127.0.0.1:18191/demo/batches', {
            'targets': [{'agentId': item} for item in targets], 'input': v.INPUT,
            'contextId': context, 'stream': False, 'timeoutMillis': 10000}, headers)
        evidence.update(httpStatus=status, submission=submitted, targets=targets)
        if status != 202:
            return
        parent = submitted['parentInvocationId']
        deadline = time.monotonic() + 12
        while time.monotonic() < deadline:
            observed_status, observation = v.request('http://127.0.0.1:18191' + submitted['observationUrl'])
            if observed_status != 200:
                raise ValueError('Call result observation unavailable')
            time.sleep(.25)
        scan = s.broker('scan', checkpoint=checkpoint)
        if scan.get('complete') is not True:
            raise ValueError('Broker interval incomplete')
        status, body = v.request(url, headers=registry_headers)
        evidence['candidateAfter'] = {'httpStatus': status, 'emptyCandidates': empty_candidates(status, body)}
        if not empty_candidates(status, body):
            raise ValueError('No-candidate precondition changed during the call')
        query_status, query = v.request('http://127.0.0.1:18191/demo/batches/' + parent)
        after = v.execution_counts()
        checks = rejection_checks(observation, scan['events'], query_status, query, before, after)
        evidence.update(checks=checks, passed=all(checks.values()), observation=observation,
                        events=scan['events'], queryStatus=query_status, productQuery=query,
                        executionBefore=before, executionAfter=after)
    except Exception as error:
        evidence.update(passed=False, fixtureErrorType=type(error).__name__,
                        fixtureError='No-candidate prerequisite or observation failed')
        raise
    finally:
        save_safe(output, evidence, token)
