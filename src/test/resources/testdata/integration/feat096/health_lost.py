"""FEAT096 A16/SC-11: real heartbeat loss, no deregistration or invented health result."""
from contextlib import contextmanager
import os
from pathlib import Path
import signal
import subprocess
import sys
import time
import uuid

from discovery import empty_candidates, rejection_checks
from journey import save_safe


def single_online(status, body):
    rows = body.get('instances', []) if isinstance(body, dict) else []
    return (status == 200 and len(rows) == 1 and isinstance(rows[0], dict)
            and rows[0].get('health') == 'ONLINE' and bool(rows[0].get('instanceId')))


@contextmanager
def paused_owned_process(lifecycle, role, evidence):
    """pidfd pins the exact process; a separate guard resumes on EOF or timeout."""
    pid = lifecycle.owned(role)
    if not pid or not lifecycle.ready(role):
        raise ValueError('Owned ready leaf required')
    fd = os.pidfd_open(pid)
    guard_code = '''import os,signal,sys,select
fd=os.pidfd_open(int(sys.argv[1]))
sys.stdout.buffer.write(b'R');sys.stdout.buffer.flush()
try:
    select.select([sys.stdin.buffer],[],[],240)
finally:
    try: signal.pidfd_send_signal(fd,signal.SIGCONT)
    except ProcessLookupError: pass
    os.close(fd)
'''
    guard = subprocess.Popen([sys.executable, '-c', guard_code, str(pid)], stdin=subprocess.PIPE,
                             stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
    try:
        import select
        if not select.select([guard.stdout], [], [], 5)[0] or guard.stdout.read(1) != b'R':
            raise ValueError('Independent resume guard unavailable')
        if lifecycle.owned(role) != pid:
            raise ValueError('Leaf process ownership changed')
        signal.pidfd_send_signal(fd, signal.SIGSTOP)
        deadline = time.monotonic() + 2
        while time.monotonic() < deadline:
            state = Path(f'/proc/{pid}/stat').read_text().rsplit(')', 1)[1].split()[0]
            if state in {'T', 't'}:
                break
            time.sleep(.02)
        else:
            raise ValueError('Leaf did not enter stopped state')
        evidence.update(pausedPid=pid, independentResumeGuard=True)
        yield pid
    finally:
        try:
            signal.pidfd_send_signal(fd, signal.SIGCONT)
        except ProcessLookupError:
            evidence['leafDisappeared'] = True
        os.close(fd)
        if guard.stdin:
            guard.stdin.close()  # EOF also releases the independent guard.
        try:
            guard.wait(timeout=6)
        except subprocess.TimeoutExpired:
            guard.terminate()
            guard.wait(timeout=3)
        guard.stdout.close()
        evidence['resumeSignalSent'] = True


def run(s, v, output):
    target, role = s.TARGETS[1], 'hotel'
    # A16 discovery rejection is before permission or model execution.
    v.IDENTITY_MODE = 'unissued'
    headers = v.identity_headers()
    token = headers['x-origin-authorization']
    registry_headers = {'Authorization': 'Bearer ' + os.environ.get('RDC_REGISTRY_TOKEN', 'feat096-local-registry-token'),
                        'X-Tenant-ID': os.environ.get('AGENT_BUS_TENANT', 'feat096')}
    url = 'http://127.0.0.1:18096/v2/agents/' + target
    identifier = 'health-lost-' + str(uuid.uuid4())
    evidence = {'case': 'registryHealthLost', 'passed': False, 'requirement': 'FEAT096 A16/SC-11'}
    try:
        status, candidates = v.request(url + '/instances', headers=registry_headers)
        if not single_online(status, candidates):
            raise ValueError('Exactly one online real target instance required')
        instance_id = candidates['instances'][0]['instanceId']
        evidence['initialInstanceId'] = instance_id
        s.route(target)
        before = v.execution_counts()
        if set(before) != set(s.TARGETS):
            raise ValueError('All leaf execution counters required')
        with paused_owned_process(s.lifecycle_driver, role, evidence) as pid:
            deadline = time.monotonic() + 120
            samples = []
            while time.monotonic() < deadline:
                status, candidates = v.request(url + '/instances', headers=registry_headers)
                samples.append({'at': time.time(), 'httpStatus': status,
                                'empty': empty_candidates(status, candidates)})
                if empty_candidates(status, candidates):
                    break
                time.sleep(.5)
            evidence['healthSamples'] = samples
            if not empty_candidates(status, candidates):
                raise ValueError('Real heartbeat loss did not remove live candidates within observation budget')
            card_status, card = v.request(url + '/card', headers=registry_headers)
            if card_status != 200 or not card:
                raise ValueError('Logical registration must remain after heartbeat loss')
            for item in s.TARGETS:
                if item != target:
                    s.route(item)
            checkpoint = s.broker('checkpoint')
            status, submitted = v.request('http://127.0.0.1:18191/demo/batches', {
                'targets': [{'agentId': target}], 'input': v.INPUT,
                'contextId': identifier, 'stream': False, 'timeoutMillis': 10000}, headers)
            evidence.update(httpStatus=status, submission=submitted, logicalRegistrationPreserved=True)
            if status != 202:
                raise ValueError('Call observation handle unavailable')
            deadline = time.monotonic() + 12
            while time.monotonic() < deadline:
                status, observation = v.request('http://127.0.0.1:18191' + submitted['observationUrl'])
                if status != 200:
                    raise ValueError('Call observation unavailable')
                time.sleep(.2)
            status, candidates = v.request(url + '/instances', headers=registry_headers)
            if not empty_candidates(status, candidates) or s.lifecycle_driver.owned(role) != pid:
                raise ValueError('Health-loss window changed during invocation')
            state = Path(f'/proc/{pid}/stat').read_text().rsplit(')', 1)[1].split()[0]
            if state not in {'T', 't'}:
                raise ValueError('Independent pause guard expired during observation')
            query_status, query = v.request('http://127.0.0.1:18191/demo/batches/' + submitted['parentInvocationId'])
            evidence.update(observation=observation, productQuery=query, queryStatus=query_status)
        # Recovery is part of the negative Oracle: no queued late invocation
        # may become hidden merely because the target was paused while checked.
        deadline = time.monotonic() + 75
        while time.monotonic() < deadline:
            status, candidates = v.request(url + '/instances', headers=registry_headers)
            if (single_online(status, candidates) and candidates['instances'][0]['instanceId'] == instance_id
                    and s.lifecycle_driver.ready(role)):
                break
            time.sleep(.5)
        else:
            raise ValueError('Same real instance did not recover after resume')
        deadline = time.monotonic() + 12
        while time.monotonic() < deadline:
            after = v.execution_counts()
            if any(after[t]['invoked'] != before[t]['invoked'] for t in before):
                break
            time.sleep(.25)
        scan = s.broker('scan', checkpoint=checkpoint)
        if scan.get('complete') is not True:
            raise ValueError('Full loss/recovery Broker interval incomplete')
        checks = rejection_checks(observation, scan['events'], query_status, query, before, after)
        checks['sameInstanceRecovered'] = candidates['instances'][0]['instanceId'] == instance_id
        evidence.update(checks=checks, passed=all(checks.values()), events=scan['events'],
                        executionBefore=before, executionAfter=after, recoveryObserved=True)
        if (observation.get('failure') or {}).get('code') == 'CALL_FAILED':
            raise ValueError('Generic adapter failure cannot establish explicit route rejection')
    except Exception as error:
        evidence.update(passed=False, fixtureErrorType=type(error).__name__,
                        fixtureError='Health-loss prerequisite, recovery or observation failed')
        raise
    finally:
        save_safe(output, evidence, token)
