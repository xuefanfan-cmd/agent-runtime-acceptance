"""Feature A8: reject an invalid reference without damaging a real live subscription.

All Task/reference values come from actual Bus responses. SSE bodies are inspected
in memory; evidence retains only classifications, task identifiers and timestamps.
"""
import http.client
import json
import os
import re
import socket
import threading
import time
import uuid
from urllib.error import URLError

from journey import query_invariants, save_safe, task_evidence, broker_task_witnesses, task_headers


def task_frame_facts(result, expected_task):
    """Inspect every protocol Task wrapper, not just the first matching wrapper.

    Artifact/message ids are not Task ids. Unknown payloads remain unassociated
    and cannot establish a legal positive-control subscription.
    """
    identifiers, states = [], []
    pending = [(result, 0)]
    malformed = False
    while pending:
        node, depth = pending.pop()
        if depth > 32 or not isinstance(node, dict):
            malformed = True
            continue
        wrappers = [key for key in ('task', 'statusUpdate', 'artifactUpdate') if key in node]
        identifier = node.get('taskId')
        if identifier is None and (not wrappers or 'status' in node or 'artifacts' in node):
            identifier = node.get('id')
        if identifier is not None:
            if not isinstance(identifier, str) or not identifier:
                malformed = True
            else:
                identifiers.append(identifier)
        # If both protocol Task identity aliases occur, neither can conceal the other.
        if 'taskId' in node and 'id' in node and ('status' in node or 'artifacts' in node):
            alternate = node['id']
            if not isinstance(alternate, str) or not alternate:
                malformed = True
            else:
                identifiers.append(alternate)
        status = node.get('status')
        if status is not None:
            if not isinstance(status, dict):
                malformed = True
            elif status.get('state') is not None:
                if not isinstance(status['state'], str):
                    malformed = True
                else:
                    states.append(status['state'])
        for key in wrappers:
            pending.append((node[key], depth + 1))
    foreign = any(identifier != expected_task for identifier in identifiers)
    contradictory_state = len(set(states)) > 1
    malformed |= contradictory_state
    return {'taskMatches': bool(identifiers) and not foreign and not malformed,
            'foreignTask': foreign, 'malformed': malformed,
            'state': states[0] if states and not contradictory_state else None}


def classify_frame(body, task):
    """Do not let an error frame hide a result, artifact or task-content leak."""
    try:
        value = json.loads(body)
    except (ValueError, UnicodeError, RecursionError):
        return {'malformed': True, 'data': True}
    if not isinstance(value, dict):
        return {'malformed': True, 'data': True}
    error = value.get('error')
    result = value.get('result')
    text = json.dumps(error, ensure_ascii=False) if isinstance(error, dict) else ''
    reference_rejection = bool(error and re.search(
        r'(stream[ _-]?(ref|reference)|流引用|流式引用)', text, re.I)
        and re.search(r'(invalid|illegal|unknown|not found|malformed|mismatch|does not match|'
                      r'not valid for|无效|非法|不存在|不匹配)', text, re.I))
    expiry_rejection = bool(error and re.search(r'(stream|reference|引用)', text, re.I)
        and re.search(r'(expired|expiry|过期)', text, re.I))
    quota_rejection = bool(error and re.search(r'(subscription|stream|订阅|流)', text, re.I)
        and re.search(r'(quota|too many|limit exceeded|限额|超限|过多)', text, re.I))
    tenant_rejection = bool(error and re.search(r'(tenant|scope|租户|作用域)', text, re.I)
        and re.search(r'(denied|forbidden|mismatch|invalid|unauthorized|拒绝|不匹配|无权)', text, re.I))
    # FEAT does not freeze the error schema. Diagnostic error.data and extra
    # envelope fields alone are not business stream data.
    data = result is not None
    facts = task_frame_facts(result if isinstance(result, dict) else {}, task)
    if result is not None and not isinstance(result, dict):
        facts['malformed'] = True
    return {'error': bool(error), 'errorCode': error.get('code') if isinstance(error, dict) else None,
            'taskNotFound': isinstance(error, dict) and error.get('code') == -32001,
            'referenceRejected': reference_rejection,
            'expiryRejected': expiry_rejection, 'quotaRejected': quota_rejection,
            'tenantRejected': tenant_rejection,
            'data': data, **facts}


class Subscription:
    """Bounded HTTP/SSE reader; socket shutdown also interrupts a silent stream."""
    def __init__(self, port, task, reference, tenant, headers, seconds=50, markers=()):
        self.port, self.task, self.reference = port, task, reference
        target = {18192:'travel-trip',18193:'travel-hotel',18194:'travel-hotel-alt'}.get(port)
        self.tenant, self.headers, self.seconds = tenant, task_headers(headers, target=target), seconds
        self.marker_observer = StreamMarkerObserver(markers) if markers else None
        self.lock = threading.Lock()
        self.frames = []
        self.status = None
        self.content_type = ''
        self.ended_at = None
        self.transport_error = False
        self.closed_by_test = False
        self.timed_out = False
        self.connection = http.client.HTTPConnection('127.0.0.1', port, timeout=5)
        self.sock = None
        self.thread = threading.Thread(target=self._read, daemon=True)

    def start(self):
        self.thread.start()
        return self

    def _shutdown(self):
        if self.sock is not None:
            try:
                self.sock.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass

    def _expire(self):
        self.timed_out = True
        self._shutdown()

    def _record(self, body):
        frame = classify_frame(body, self.task)
        if self.marker_observer is not None:
            frame.update(self.marker_observer.observe(body))
        frame['at'] = time.monotonic()
        with self.lock:
            self.frames.append(frame)

    def _read(self):
        timer = threading.Timer(self.seconds, self._expire)
        timer.daemon = True
        timer.start()
        try:
            payload = {'jsonrpc': '2.0', 'id': str(uuid.uuid4()), 'method': 'SubscribeToTask',
                       'params': {'id': self.task, 'tenant': self.tenant}}
            headers = {**self.headers, 'X-OpenJiuwen-Stream-Ref': self.reference,
                       'Content-Type': 'application/json', 'Accept': 'text/event-stream'}
            self.connection.connect()
            self.sock = self.connection.sock
            self.sock.settimeout(self.seconds)
            self.connection.request('POST', '/a2a', json.dumps(payload).encode(), headers)
            response = self.connection.getresponse()
            self.status = response.status
            self.content_type = response.getheader('Content-Type', '').split(';')[0].lower()
            if self.content_type != 'text/event-stream':
                # Limit error bodies; truncated/unknown bodies cannot pass the Oracle.
                self._record(response.read(65537))
            else:
                data, size = [], 0
                while True:
                    line = response.readline(65537)
                    if not line:
                        if data:
                            self._record(b'\n'.join(data))
                        break
                    size += len(line)
                    if size > 65536:
                        self._record(b'oversized-unclassified-frame')
                        break
                    line = line.rstrip(b'\r\n')
                    if not line:
                        if data:
                            self._record(b'\n'.join(data))
                        data, size = [], 0
                    elif line.startswith(b'data:'):
                        data.append(line[5:].lstrip(b' '))
                    elif not line.startswith((b':', b'event:', b'id:', b'retry:')):
                        self._record(b'unclassified-sse-line')
            response.close()
        except (OSError, http.client.HTTPException):
            if not self.closed_by_test and not self.timed_out:
                self.transport_error = True
        finally:
            timer.cancel()
            self.connection.close()
            self.ended_at = time.monotonic()

    def snapshot(self):
        with self.lock:
            frames = list(self.frames)
        return {'httpStatus': self.status, 'contentType': self.content_type,
                'frames': frames, 'endedAt': self.ended_at, 'transportError': self.transport_error,
                'timedOut': self.timed_out, 'closedByTest': self.closed_by_test}

    def close(self):
        if self.thread.is_alive():
            self.closed_by_test = True
            self._shutdown()
            self.thread.join(6)
        if self.thread.is_alive():
            raise RuntimeError('Subscription reader did not stop')


class StreamMarkerObserver:
    """Track diagnostic output text across SSE chunks; retain no raw body.

    Markers must be generated by the leaf after the request has arrived, not
    placed in shared input. Otherwise a match in Bus request data proves nothing
    about stream transport. This helper observes markers; it does not create them.
    """
    def __init__(self, markers):
        if (not 1 <= len(markers) <= 32 or len(set(markers)) != len(markers)
                or any(not isinstance(m, str) or not re.fullmatch(r'feat096-stream-[a-f0-9-]{32,64}', m)
                       for m in markers)):
            raise ValueError('Distinct generated stream markers required')
        self.markers = tuple(markers)
        self.tail = ''
        self.keep = max(map(len, markers)) - 1

    def observe(self, body):
        try:
            value = json.loads(body)
        except (ValueError, UnicodeError, RecursionError):
            return {'streamMarkerObservationComplete': False, 'streamMarkerMatches': []}
        if not isinstance(value, dict) or not isinstance(value.get('result'), dict):
            return {'streamMarkerObservationComplete': False, 'streamMarkerMatches': []}
        # A2A text/data parts only. Task ids, metadata and error messages cannot
        # establish that a marker was carried in the actual business stream.
        pending, pieces = [(value['result'], 0)], []
        while pending:
            node, depth = pending.pop()
            if depth > 32:
                return {'streamMarkerObservationComplete': False, 'streamMarkerMatches': []}
            if isinstance(node, dict):
                if isinstance(node.get('text'), str) and node.get('kind', 'text') == 'text':
                    pieces.append(node['text'])
                if node.get('kind', 'data') == 'data' and isinstance(node.get('data'), dict):
                    content = node['data'].get('content')
                    if isinstance(content, str):
                        pieces.append(content)
                for key in ('task', 'statusUpdate', 'artifactUpdate', 'status', 'message',
                            'artifact', 'artifacts', 'parts'):
                    if key in node:
                        pending.append((node[key], depth + 1))
            elif isinstance(node, list):
                pending.extend((item, depth + 1) for item in reversed(node))
        joined = self.tail + ''.join(pieces)
        matches = [i for i, marker in enumerate(self.markers) if marker in joined]
        self.tail = joined[-self.keep:]
        return {'streamMarkerObservationComplete': True, 'streamMarkerMatches': matches}


def invalid_reference_checks(positive, negative, attacked_at, rejected_at):
    frames = positive['frames']
    rejected = negative['frames']
    valid = [f for f in frames if f.get('taskMatches') and not f.get('error')]
    return {
        'legalSubscriptionEstablishedBeforeAttack': positive['httpStatus'] == 200
            and positive['contentType'] == 'text/event-stream'
            and any(f['at'] < attacked_at for f in valid),
        # A8 requires rejection, not revealing whether a Task/reference exists.
        # TaskNotFound is attributable to the changed reference only with the
        # same live Task/identity/endpoint positive control before AND after.
        'explicitReferenceRejection': (negative['httpStatus'] is not None
            and (400 <= negative['httpStatus'] < 500
                 or negative['httpStatus'] == 200 and any(f.get('error') for f in rejected)))
            and any(v['at'] < attacked_at for v in valid)
            and any(v['at'] > rejected_at for v in valid),
        'noNegativeStreamData': not any(
            f.get('data') or f.get('malformed') for f in rejected),
        'negativeResponseFinished': negative['endedAt'] is not None
            and not negative['timedOut'] and not negative['transportError'],
        'sameLegalSubscriptionContinues': any(f['at'] > rejected_at for f in valid)
            and not any(f.get('error') or f.get('foreignTask') or f.get('malformed') for f in frames)
            and not positive['transportError'] and not positive['timedOut'],
    }


def genuine_other_task_control(first_task, second_task, first_ref, second_ref, snapshot, attacked_at):
    return (bool(first_task) and bool(second_task) and first_task != second_task
            and bool(first_ref) and bool(second_ref) and first_ref != second_ref
            and snapshot['httpStatus'] == 200 and snapshot['contentType'] == 'text/event-stream'
            and not snapshot['transportError'] and not snapshot['timedOut']
            and any(f.get('taskMatches') and not f.get('error') and f['at'] < attacked_at
                    for f in snapshot['frames'])
            and not any(f.get('error') or f.get('foreignTask') or f.get('malformed')
                        for f in snapshot['frames']))


def sibling_checks(streams, targets, closed_target, closed_at, tasks, before, after):
    """SC-06: only the selected connection closes; siblings reach real completion."""
    siblings = [t for t in targets if t != closed_target]
    terminal = {'TASK_STATE_COMPLETED', 'TASK_STATE_FAILED', 'TASK_STATE_REJECTED', 'TASK_STATE_CANCELED'}
    exact = set(streams) == set(targets) and len(targets) == 3 and closed_target in targets
    if not exact:
        return {'threeOriginalSubscriptions': False}
    closed = streams[closed_target]
    task_map = {t['target']: t for t in tasks}
    return {
        'allThreeInitiallyLive': all(s['httpStatus'] == 200 and s['contentType'] == 'text/event-stream'
            and any(f.get('taskMatches') and not f.get('error') and f['at'] < closed_at
                    for f in s['frames'])
            and not any(f.get('state') in terminal and f['at'] < closed_at for f in s['frames'])
            for s in streams.values()),
        'selectedConnectionClosedByTest': closed['closedByTest'] and closed['endedAt'] is not None
            and closed['endedAt'] <= closed_at and not closed['timedOut'] and not closed['transportError'],
        'siblingsContinueToCompletedOnOriginalConnections': all(
            not streams[t]['closedByTest'] and not streams[t]['transportError'] and not streams[t]['timedOut']
            and any(f.get('taskMatches') and f.get('state') == 'TASK_STATE_COMPLETED' and f['at'] > closed_at
                    for f in streams[t]['frames']) for t in siblings),
        'noCrossTaskOrStreamErrors': all(not any(f.get('foreignTask') or f.get('error') or f.get('malformed')
            for f in s['frames']) for s in streams.values()),
        'siblingsActuallyCompleted': len(tasks) == 2 and set(task_map) == set(siblings)
            and all(task_map[t]['task'].get('id') == task_map[t]['requestedTaskId']
                    and task_map[t]['task'].get('status', {}).get('state') == 'TASK_STATE_COMPLETED'
                    for t in siblings),
        'noRestartGateExpiryOrRepeatInvocation': set(before) == set(after) == set(targets)
            and all(before[t]['processId'] == after[t]['processId']
                    and before[t]['holdTimeouts'] == after[t]['holdTimeouts']
                    and after[t]['invoked'] - before[t]['invoked'] == 1 for t in targets),
    }


def permission_outage_checks(streams, targets, started_at, tasks, before, after, calls):
    task_map = {item['target']: item for item in tasks}
    return {
        'threeOriginalStreamsContinue': set(streams) == set(targets) and all(
            row['httpStatus'] == 200 and row['contentType'] == 'text/event-stream'
            and not row['closedByTest'] and not row['timedOut'] and not row['transportError']
            and any(f.get('taskMatches') and not f.get('error') and f['at'] < started_at
                    for f in row['frames'])
            and any(f.get('taskMatches') and f.get('state') == 'TASK_STATE_COMPLETED'
                    and f['at'] > started_at for f in row['frames'])
            and not any(f.get('error') or f.get('foreignTask') or f.get('malformed') for f in row['frames'])
            for row in streams.values()),
        'originalTasksActuallyComplete': len(tasks) == len(targets) and set(task_map) == set(targets)
            and all(task_map[t]['task'].get('id') == task_map[t]['requestedTaskId']
                and task_map[t]['task'].get('status', {}).get('state') == 'TASK_STATE_COMPLETED' for t in targets),
        'noPermissionRecheckForEstablishedStreams': not any(e['path'].endswith('/invocations:check')
            for rows in calls.values() for e in rows),
        'noRestartHoldExpiryOrRepeatedInvoke': set(before) == set(after) == set(targets)
            and all(before[t]['processId'] == after[t]['processId']
                and before[t]['holdTimeouts'] == after[t]['holdTimeouts']
                and after[t]['invoked'] - before[t]['invoked'] == 1 for t in targets),
    }


def independent_checks(streams, targets, started_at, tasks, before, after, events):
    checks = permission_outage_checks(streams, targets, started_at, tasks, before, after,
                                     {'relay': [], 'caller': [], 'callee': []})
    checks.pop('noPermissionRecheckForEstablishedStreams')
    checks['eachStreamContainsOnlyItsOwnMarker'] = set(streams) == set(targets) and all(
        {index for frame in streams[t]['frames'] for index in frame.get('streamMarkerMatches', [])} == {i}
        and all(frame.get('streamMarkerObservationComplete') is True for frame in streams[t]['frames'])
        for i, t in enumerate(targets))
    checks['eachLeafActuallyEmittedOneMarker'] = all(
        after[t].get('streamMarkerEmissions', 0) - before[t].get('streamMarkerEmissions', 0) == 1
        for t in targets)
    checks['fullBusIntervalInspectedWithoutStreamContent'] = bool(events) and all(
        event.get('streamMarkerObservationComplete') is True and event.get('streamMarkerMatches') == []
        for event in events)
    return checks


def overlapping_output_window(streams, targets):
    """The fixture must produce overlapping real streams to exercise isolation."""
    intervals = []
    for target in targets:
        frames = streams[target]['frames']
        starts = [f['at'] for f in frames if f.get('streamMarkerMatches')]
        ends = [f['at'] for f in frames if f.get('taskMatches') and f.get('state') == 'TASK_STATE_COMPLETED']
        if not starts or not ends:
            return False
        intervals.append((min(starts), min(ends)))
    return max(start for start, _ in intervals) < min(end for _, end in intervals)


def run_close_sibling(s, v, output, case='streamCloseSibling'):
    v.IDENTITY_MODE = 'real'
    headers = v.identity_headers()
    token = headers['x-origin-authorization']
    if os.environ.get('RDC_TRUSTED_CONTEXT'):
        headers['x-trusted-context'] = os.environ['RDC_TRUSTED_CONTEXT']
    targets = list(s.TARGETS)
    closed_target = targets[1]  # C, preserving B and D's original subscriptions.
    identifier = 'close-sibling-' + str(uuid.uuid4())
    owned, readers = [], {}
    fault_owned = False
    outage = case == 'streamRdcFailureAfterStart'
    independent = case == 'streamIndependent'
    observer = 'http://127.0.0.1:18097'
    evidence = {'case': case, 'passed': False, 'requirement': 'FEAT096 A10' if outage else 'FEAT096 A8/SC-06'}

    def control(target, action):
        status, value = v.request(f'http://127.0.0.1:{s.PORTS[target]}/demo/execution/control',
                                 {'id': identifier, 'action': action})
        if status != 200 or value.get('controlId') not in (identifier, ''):
            raise ValueError('Owned stream control unavailable')
        return value

    try:
        if outage:
            initial = v.rdc_observations()
            if any(row.get('transportFault') or row.get('responseGate') or row.get('heldResponses')
                   for row in initial.values()):
                raise ValueError('RDC roles must have no existing faults')
        before = v.execution_counts()
        if set(before) != set(targets) or any(not c.get('controlsEnabled') or c.get('controlId')
                or c.get('waiting') or c.get('delayMillis') or c.get('failExecution') for c in before.values()):
            raise ValueError('Idle controls on three leaves required')
        checkpoint = s.broker('checkpoint')
        for target in targets:
            owned.append(target)
            control(target, 'hold-marked' if independent else 'hold')
        status, submitted = v.request('http://127.0.0.1:18191/demo/batches', {
            'targets': [{'agentId': t} for t in targets], 'input': v.INPUT,
            'contextId': identifier, 'stream': True, 'timeoutMillis': 120000}, headers)
        evidence['submission'] = submitted
        if status != 202:
            raise ValueError('Real stream batch not accepted')
        parent = submitted['parentInvocationId']
        query_url = 'http://127.0.0.1:18191/demo/batches/' + parent
        deadline = time.monotonic() + 35
        references, query = {}, {}
        while time.monotonic() < deadline:
            query_status, query = v.request(query_url)
            if query_status == 200:
                scan = s.broker('scan', checkpoint=checkpoint)
                if scan.get('complete') is not True:
                    raise ValueError('Incomplete real Broker observation')
                original_children = broker_task_witnesses(scan['events'], parent, targets)
                references = {c['targetAgentId']: (c['runtimeTaskId'], c['streamRef'])
                              for c in original_children if c.get('streamRef')}
                if set(references) == set(targets):
                    break
            _, observation = v.request('http://127.0.0.1:18191' + submitted['observationUrl'])
            if observation.get('failure'):
                raise ValueError('Common business prerequisite failed')
            time.sleep(.25)
        counts = v.execution_counts()
        evidence.update(referenceWindowQuery=query, referenceWindowCounts=counts,
                        referenceWindowCount=len(references))
        if (set(references) != set(targets) or len({p[1] for p in references.values()}) != 3
                or any(counts[t].get('waiting') != 1 or counts[t]['holdTimeouts'] != before[t]['holdTimeouts']
                       for t in targets)):
            raise ValueError('Three held real Tasks and independent references required')
        evidence['independentTaskWitnesses'] = original_children
        initial_tasks = task_evidence(s, v, original_children, headers)
        _, query = v.request(query_url)
        evidence['workingWindowQuery'] = query
        if not all(item['task'].get('id') == item['requestedTaskId']
                   and item['task'].get('status', {}).get('state') == 'TASK_STATE_WORKING' for item in initial_tasks):
            raise ValueError('Actual working Task prerequisites not reached')
        tenant = os.environ.get('AGENT_BUS_TENANT', 'feat096')
        markers = [counts[t].get('streamMarker', '') for t in targets] if independent else []
        if independent:
            StreamMarkerObserver(markers)  # distinct generated marker validation
        for target in targets:
            task, reference = references[target]
            readers[target] = Subscription(s.PORTS[target], task, reference, tenant, headers,
                                           seconds=260, markers=markers).start()
        deadline = time.monotonic() + 8
        while time.monotonic() < deadline:
            snapshots = {t: reader.snapshot() for t, reader in readers.items()}
            if all(any(f.get('taskMatches') and not f.get('error') for f in x['frames'])
                   for x in snapshots.values()):
                break
            if any(x['endedAt'] is not None for x in snapshots.values()):
                break
            time.sleep(.1)
        snapshots = {t: reader.snapshot() for t, reader in readers.items()}
        if not all(x['httpStatus'] == 200 and x['contentType'] == 'text/event-stream'
                   and x['endedAt'] is None and any(f.get('taskMatches') and not f.get('error')
                   for f in x['frames']) for x in snapshots.values()):
            raise ValueError('Three simultaneously live subscriptions not established')
        if outage:
            fault_owned = True
            status, fault = v.request(observer + '/_demo/transport-fault',
                                      {'id': identifier, 'mode': 'disconnect'})
            if status != 200 or fault.get('configured') is not True:
                raise ValueError('Relay permission fault unavailable')
            canary = identifier + '-canary'
            rpc_before_canary = v.rdc_observations()
            try:
                v.request(observer + '/v2/authorization/invocations:check', {
                    'requestId': canary, 'conversationId': identifier, 'callerAgentId': 'travel-mainplan',
                    'targetAgentIds': [targets[0]], 'operation': 'SendMessage'}, headers)
            except (URLError, http.client.RemoteDisconnected, ConnectionError):
                pass
            current = v.rdc_observations()
            hits = [e for e in v.rdc_delta(rpc_before_canary, current)['relay']
                    if e.get('faultId') == identifier and e.get('correlation', {}).get('requestId') == canary]
            if (len(hits) != 1 or hits[0].get('upstreamContacted') is not False
                    or hits[0].get('faultMode') != 'disconnect'):
                raise ValueError('Actual Relay connection fault not proven')
            evidence['faultCanary'] = hits
            fault_expiry = current['relay']['transportFault']['expiresAt']
            rpc_during_fault = current  # exclude explicit test canary from product counts
        elif not independent:
            readers[closed_target].close()
        closed_at = time.monotonic()
        evidence.update(closedTarget=None if outage or independent else closed_target, boundaryAt=closed_at,
                        originalChildren=original_children, initialStreams=snapshots,
                        distinctRealReferences=True)
        for target in targets:
            control(target, 'release')
        deadline = time.monotonic() + 240
        siblings = targets if outage or independent else [t for t in targets if t != closed_target]
        while time.monotonic() < deadline:
            snapshots = {t: reader.snapshot() for t, reader in readers.items()}
            if outage and time.time() >= fault_expiry - 20:
                previous_expiry = fault_expiry
                if time.time() >= previous_expiry:
                    raise ValueError('Continuous Relay fault lease lost')
                status, fault = v.request(observer + '/_demo/transport-fault',
                                          {'id': identifier, 'mode': 'disconnect'})
                current = v.rdc_observations()
                fault_expiry = current['relay'].get('transportFault', {}).get('expiresAt', 0)
                if status != 200 or time.time() >= previous_expiry or fault.get('configured') is not True:
                    raise ValueError('Continuous owned Relay fault renewal failed')
                evidence.setdefault('faultLeaseRenewals', []).append(
                    {'previousExpiry':previous_expiry,'renewedAt':time.time(),'expiresAt':fault_expiry})
            if all(any(f.get('taskMatches') and f.get('state') == 'TASK_STATE_COMPLETED'
                       and f['at'] > closed_at for f in snapshots[t]['frames']) for t in siblings):
                break
            if any(snapshots[t]['endedAt'] is not None and not any(
                    f.get('taskMatches') and f.get('state') == 'TASK_STATE_COMPLETED'
                    for f in snapshots[t]['frames']) for t in siblings):
                break
            time.sleep(.1)
        # Query the original Tasks, not new Tasks that might conceal a restarted call.
        final_tasks = task_evidence(s, v, [c for c in original_children if c['targetAgentId'] in siblings], headers)
        after = v.execution_counts()
        snapshots = {t: reader.snapshot() for t, reader in readers.items()}
        if outage:
            current = v.rdc_observations()
            if (time.time() >= fault_expiry or current['relay'].get('transportFault', {}).get('id') != identifier
                    or current['callee'].get('transportFault') or current['caller'].get('transportFault')):
                raise ValueError('Required isolated Relay fault window no longer active')
            calls = v.rdc_delta(rpc_during_fault, current)
            checks = permission_outage_checks(snapshots, targets, closed_at, final_tasks, before, after, calls)
            evidence.update(rdcCallsDuringFault=calls, faultExpiresAt=fault_expiry, observedAt=time.time())
        elif independent:
            scan = s.broker('scan', checkpoint=checkpoint, streamMarkers=markers)
            if scan.get('complete') is not True:
                raise ValueError('Complete stream content Broker interval required')
            checks = independent_checks(snapshots, targets, closed_at, final_tasks, before, after, scan['events'])
            evidence.update(busEvents=scan['events'], checks=checks,
                            streams=snapshots, finalTasks=final_tasks,
                            overlappingOutput=overlapping_output_window(snapshots, targets))
            if not evidence['overlappingOutput']:
                raise ValueError('Concurrent real stream output window not reached')
        else:
            checks = sibling_checks(snapshots, targets, closed_target, closed_at, final_tasks, before, after)
        checks['queryPreservesOriginalMembers'] = query_invariants(query, parent, targets)
        evidence['queryTaskAssociationObservation'] = all(any(
            q.get('targetAgentId') == c['targetAgentId'] and q.get('runtimeTaskId') == c['runtimeTaskId']
            for q in query.get('childResults', [])) for c in original_children)
        evidence.update(streams=snapshots, finalTasks=final_tasks, executionBefore=before,
                        executionAfter=after, checks=checks, passed=all(checks.values()))
        if any(before[t]['processId'] != after[t]['processId']
               or before[t]['holdTimeouts'] != after[t]['holdTimeouts'] for t in targets):
            raise ValueError('Process or hold prerequisite changed during observation')
        if any(snapshots[t]['timedOut'] for t in targets):
            raise ValueError('Fixture subscription observation deadline reached')
        if any(item['task'].get('status', {}).get('state') not in {
                'TASK_STATE_COMPLETED', 'TASK_STATE_FAILED', 'TASK_STATE_REJECTED', 'TASK_STATE_CANCELED'}
                for item in final_tasks):
            raise ValueError('Actual sibling Tasks did not settle within the observation window')
    except Exception as error:
        evidence.update(passed=False, fixtureErrorType=type(error).__name__,
                        fixtureError='Sibling stream prerequisite or observation unavailable')
        raise
    finally:
        errors = []
        if fault_owned:
            try:
                status, _ = v.request(observer + '/_demo/transport-fault', {'id': identifier, 'mode': 'clear'})
                if status != 200:
                    errors.append('relay-fault')
            except (OSError, ValueError):
                errors.append('relay-fault')
        for target, reader in readers.items():
            try:
                reader.close()
            except RuntimeError:
                errors.append('subscription-' + target)
        for target in owned:
            try:
                control(target, 'release')
                deadline = time.monotonic() + 3
                while time.monotonic() < deadline and v.execution_counts()[target].get('waiting'):
                    time.sleep(.1)
                value = control(target, 'reset')
                if value.get('controlId') or value.get('waiting'):
                    errors.append(target)
            except (OSError, ValueError):
                errors.append(target)
        if errors:
            evidence.update(passed=False, cleanup=errors)
        save_safe(output, evidence, token)
        if errors:
            raise RuntimeError('Owned sibling stream fixture cleanup required')


def run_invalid_reference(s, v, output, case='streamInvalidRef'):
    v.IDENTITY_MODE = 'real'
    headers = v.identity_headers()
    token = headers['x-origin-authorization']
    if os.environ.get('RDC_TRUSTED_CONTEXT'):
        headers['x-trusted-context'] = os.environ['RDC_TRUSTED_CONTEXT']
    targets = list(s.TARGETS)
    target = targets[0]
    identifier = 'invalid-ref-' + str(uuid.uuid4())
    owned, readers = [], []
    evidence = {'case': case, 'passed': False, 'requirement': 'FEAT096 A8; L2 streaming isolation'}

    def control(agent, action):
        status, value = v.request(f'http://127.0.0.1:{s.PORTS[agent]}/demo/execution/control',
                                 {'id': identifier, 'action': action})
        if status != 200 or value.get('controlId') not in (identifier, ''):
            raise ValueError('Owned stream business control unavailable')
        return value

    try:
        before = v.execution_counts()
        if set(before) != set(targets) or any(not c.get('controlsEnabled') or c.get('controlId')
                or c.get('waiting') or c.get('delayMillis') or c.get('failExecution') for c in before.values()):
            raise ValueError('Idle business controls required')
        checkpoint = s.broker('checkpoint')
        for agent in targets:
            owned.append(agent)
            control(agent, 'hold')
        status, submitted = v.request('http://127.0.0.1:18191/demo/batches', {
            'targets': [{'agentId': t} for t in targets], 'input': v.INPUT,
            'contextId': identifier, 'stream': True, 'timeoutMillis': 120000}, headers)
        evidence['submission'] = submitted
        if status != 202:
            raise ValueError('Real streaming batch not accepted')
        parent = submitted['parentInvocationId']
        query_url = 'http://127.0.0.1:18191/demo/batches/' + parent
        deadline = time.monotonic() + 35
        references = {}
        while time.monotonic() < deadline:
            _, query = v.request(query_url)
            scan = s.broker('scan', checkpoint=checkpoint)
            if scan.get('complete') is not True:
                raise ValueError('Incomplete Broker observation')
            witnesses = broker_task_witnesses(scan['events'], parent, targets)
            child = next((c for c in witnesses if c['targetAgentId'] == target), {})
            if child.get('streamRef'):
                references[child['streamRef']] = child['runtimeTaskId']
            if references:
                break
            _, observation = v.request('http://127.0.0.1:18191' + submitted['observationUrl'])
            if observation.get('failure'):
                raise ValueError('Common business prerequisite failed')
            time.sleep(.25)
        counts = v.execution_counts()
        evidence.update(referenceWindowQuery=query, referenceWindowCounts=counts,
                        referenceWindowCount=len(references))
        evidence['independentTaskWitnesses'] = witnesses
        if len(references) != 1 or counts[target].get('waiting') != 1:
            raise ValueError('Live real Task and its genuine reference required')
        actual = task_evidence(s, v, [child], headers)[0]['task']
        _, query = v.request(query_url)
        evidence['workingWindowQuery'] = query
        if actual.get('id') != child['runtimeTaskId'] or actual.get('status', {}).get('state') != 'TASK_STATE_WORKING':
            raise ValueError('Actual Task is not working')
        reference, task = next(iter(references.items()))
        tenant = os.environ.get('AGENT_BUS_TENANT', 'feat096')
        wrong_reference = 'invalid-' + str(uuid.uuid4())
        second_reader = None
        if case == 'streamCrossTask':
            # Use another real Task on the SAME leaf and with the SAME identity
            # and tenant. A foreign agent endpoint could independently reject.
            status, second = v.request('http://127.0.0.1:18191/demo/batches', {
                'targets': [{'agentId': t} for t in targets], 'input': v.INPUT,
                'contextId': identifier + '-second', 'stream': True, 'timeoutMillis': 120000}, headers)
            evidence['secondSubmission'] = second
            if status != 202 or second.get('parentInvocationId') == parent:
                raise ValueError('Second independent streaming batch unavailable')
            second_parent = second['parentInvocationId']
            second_refs = {}
            second_query = {}
            second_child = {}
            deadline = time.monotonic() + 25
            while time.monotonic() < deadline:
                _, second_query = v.request('http://127.0.0.1:18191/demo/batches/' + second_parent)
                scan = s.broker('scan', checkpoint=checkpoint)
                if scan.get('complete') is not True:
                    raise ValueError('Second Task Broker interval incomplete')
                second_witnesses = broker_task_witnesses(scan['events'], second_parent, targets)
                second_child = next((c for c in second_witnesses if c['targetAgentId'] == target), {})
                if second_child.get('streamRef'):
                    second_refs[second_child['streamRef']] = second_child['runtimeTaskId']
                if second_refs:
                    break
                _, observation = v.request('http://127.0.0.1:18191' + second['observationUrl'])
                if observation.get('failure'):
                    raise ValueError('Second Task business prerequisite failed')
                time.sleep(.25)
            current = v.execution_counts()
            evidence['secondIndependentTaskWitnesses'] = second_witnesses
            evidence['secondProductQuery'] = second_query
            if len(second_refs) != 1 or current[target].get('waiting') != 2:
                raise ValueError('Two live Tasks on the same leaf required')
            wrong_reference, second_task = next(iter(second_refs.items()))
            if wrong_reference == reference or second_task == task:
                raise ValueError('Distinct genuine Task references required')
            pair = task_evidence(s, v, [child, second_child], headers)
            if not all(item['task'].get('id') == item['requestedTaskId']
                       and item['task'].get('status', {}).get('state') == 'TASK_STATE_WORKING' for item in pair):
                raise ValueError('Both original Tasks must remain working')
            evidence.update(secondTaskId=second_task, sameEndpoint=True, sameTenant=True,
                            sameIdentity=True, distinctGenuineReferences=True)
            second_reader = Subscription(s.PORTS[target], second_task, wrong_reference, tenant, headers, seconds=300).start()
            readers.append(second_reader)
            deadline = time.monotonic() + 5
            while time.monotonic() < deadline:
                snapshot = second_reader.snapshot()
                if snapshot['endedAt'] is not None or any(f.get('taskMatches') and not f.get('error')
                                                        for f in snapshot['frames']):
                    break
                time.sleep(.1)
            snapshot = second_reader.snapshot()
            if (snapshot['httpStatus'] != 200 or snapshot['contentType'] != 'text/event-stream'
                    or snapshot['endedAt'] is not None or not any(f.get('taskMatches') and not f.get('error')
                                                                 for f in snapshot['frames'])):
                raise ValueError('Second reference positive subscription control unavailable')
        positive = Subscription(s.PORTS[target], task, reference, tenant, headers, seconds=260).start()
        readers.append(positive)
        deadline = time.monotonic() + 8
        while time.monotonic() < deadline:
            snapshot = positive.snapshot()
            if any(f.get('taskMatches') and not f.get('error') for f in snapshot['frames']):
                break
            if snapshot['endedAt'] is not None:
                break
            time.sleep(.1)
        if (positive.ended_at is not None or not any(f.get('taskMatches') and not f.get('error')
                for f in positive.snapshot()['frames'])):
            raise ValueError('Live legal subscription positive control unavailable')
        attacked_at = time.monotonic()
        negative = Subscription(s.PORTS[target], task, wrong_reference,
                                tenant, headers, seconds=8).start()
        readers.append(negative)
        negative.thread.join(10)
        rejected_at = time.monotonic()
        evidence.update(attackedAt=attacked_at, rejectedAt=rejected_at)
        # Keep the original connection open. Post-control must use this connection.
        for agent in targets:
            control(agent, 'release')
        deadline = time.monotonic() + 210
        while time.monotonic() < deadline:
            snapshot = positive.snapshot()
            if any(f.get('taskMatches') and not f.get('error') and f['at'] > rejected_at
                   for f in snapshot['frames']) or snapshot['endedAt'] is not None:
                break
            time.sleep(.1)
        after = v.execution_counts()
        checks = invalid_reference_checks(positive.snapshot(), negative.snapshot(), attacked_at, rejected_at)
        checks['queryPreservesOriginalMembers'] = query_invariants(query, parent, targets)
        evidence['queryTaskAssociationObservation'] = any(c.get('targetAgentId') == target
            and c.get('runtimeTaskId') == task for c in query.get('childResults', []))
        if second_reader is not None:
            second_snapshot = second_reader.snapshot()
            checks['otherGenuineReferenceWasUsable'] = genuine_other_task_control(
                task, second_task, reference, wrong_reference, second_snapshot, attacked_at)
            evidence['secondReferenceControl'] = second_snapshot
        checks['noHoldExpiryOrRestart'] = all(before[t]['processId'] == after[t]['processId']
            and before[t]['holdTimeouts'] == after[t]['holdTimeouts'] for t in targets)
        evidence.update(checks=checks, passed=all(checks.values()), taskId=task,
                        positive=positive.snapshot(), negative=negative.snapshot())
        if not checks['noHoldExpiryOrRestart']:
            raise ValueError('Live Task prerequisites changed during observation')
        # A8 defines rejection, not an error code or wording. An opaque error
        # must be classified as an observation gap rather than a product defect.
        if (not checks['explicitReferenceRejection'] and checks['noNegativeStreamData']
                and checks['negativeResponseFinished']):
            raise ValueError('Opaque rejection cannot establish reference validation')
    except Exception as error:
        evidence.update(passed=False, fixtureErrorType=type(error).__name__,
                        fixtureError='Live stream prerequisite or observation unavailable')
        raise
    finally:
        errors = []
        for reader in readers:
            try:
                reader.close()
            except RuntimeError:
                errors.append('subscription')
        for agent in owned:
            try:
                control(agent, 'release')
                deadline = time.monotonic() + 3
                while time.monotonic() < deadline and v.execution_counts()[agent].get('waiting'):
                    time.sleep(.1)
                value = control(agent, 'reset')
                if value.get('controlId') or value.get('waiting'):
                    errors.append(agent)
            except (OSError, ValueError):
                errors.append(agent)
        if errors:
            evidence.update(passed=False, cleanup=errors)
        save_safe(output, evidence, token)
        if errors:
            raise RuntimeError('Owned stream fixture cleanup required')
