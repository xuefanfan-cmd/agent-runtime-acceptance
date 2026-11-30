"""Real Redis write rejection before dispatch; never substitute a store implementation."""
import json
import os
from pathlib import Path
import select
import subprocess
import sys
import time
import uuid

from full_stack import lifecycle, process_environment, verify_owned_environment
from journey import save_safe


def run(s, v, case, output):
    demo = Path(s.__file__).resolve().parents[1]
    driver = lifecycle(demo)
    env = process_environment(driver.owned('mainplan'))
    try:
        manifest = Path(env['FEAT096_STACK_MANIFEST'])
        owned = json.loads(manifest.read_text())
        if not verify_owned_environment(env, owned, manifest) or not owned.get('infrastructureAcquired'):
            raise ValueError('Owned isolated infrastructure required')
    finally:
        env.clear()
    command = ['docker', 'compose', '-f', str(demo / 'bus/compose.yml'),
               'exec', '-T', 'redis', 'redis-cli', '--raw']

    def redis(*args):
        return subprocess.run(command + list(args), check=True, capture_output=True,
                              text=True, timeout=8).stdout.strip()

    original = redis('CONFIG', 'GET', 'min-replicas-to-write').splitlines()
    if original != ['min-replicas-to-write', '0']:
        raise ValueError('Unexpected Redis write policy; do not change another fault')
    pending_fault = os.environ.get('FEAT096_STORE_FAULT') == 'pending'
    if pending_fault:
        acl = subprocess.run(command[:-1] + ['--json', 'ACL', 'GETUSER', 'default'],
                             check=True, capture_output=True, text=True, timeout=8)
        acl_data = json.loads(acl.stdout)
        if isinstance(acl_data, list):
            acl_data = dict(zip(acl_data[::2], acl_data[1::2]))
        if acl_data.get('keys') != '~*' or acl_data.get('selectors'):
            raise ValueError('Unexpected ACL; do not overwrite existing permissions')
    restore_args = (['ACL', 'SETUSER', 'default', 'resetkeys', '~*'] if pending_fault else
                    ['CONFIG', 'SET', 'min-replicas-to-write', '0'])
    evidence = {'case': case, 'passed': False, 'variant': 'pending' if pending_fault else 'outbox',
                'fault': 'Redis pending key write permission denied, outbox writable' if pending_fault else
                         'Redis min-replicas-to-write=1 with zero replicas'}
    # Independent guard restores the original policy on EOF, test death, or timeout.
    code = '''import json,select,subprocess,sys
cmd=json.loads(sys.argv[1]);restore=json.loads(sys.argv[2])
sys.stdout.write('R');sys.stdout.flush()
try: select.select([sys.stdin],[],[],100)
finally: subprocess.run(cmd+restore,stdout=subprocess.DEVNULL,timeout=10)
'''
    guard = subprocess.Popen([sys.executable, '-c', code, json.dumps(command), json.dumps(restore_args)],
                             stdin=subprocess.PIPE, stdout=subprocess.PIPE)
    key = 'feat096:fault-probe:' + uuid.uuid4().hex
    try:
        if not select.select([guard.stdout], [], [], 5)[0] or guard.stdout.read(1) != b'R':
            raise ValueError('Independent restoration guard unavailable')
        for target in s.TARGETS:
            s.route(target)
        v.IDENTITY_MODE = 'unissued'
        checkpoint, before = s.broker('checkpoint'), v.execution_counts()
        if pending_fault:
            if redis('ACL', 'SETUSER', 'default', 'resetkeys', '%R~*',
                     '%W~feat096:travel-mainplan:outbox*', '%W~feat096:fault-probe:*',
                     '%W~feat096:travel-trip:*', '%W~feat096:travel-hotel:*',
                     '%W~feat096:travel-hotel-alt:*') != 'OK':
                raise ValueError('Redis ACL fault not applied')
            evidence['outboxWriteAllowed'] = redis('ACL', 'DRYRUN', 'default', 'SET',
                'feat096:travel-mainplan:outbox:probe', 'probe') == 'OK'
            rejected = redis('ACL', 'DRYRUN', 'default', 'SADD',
                'feat096:travel-mainplan:pending-active', 'probe')
            evidence['redisWritesRejected'] = 'permission' in rejected.lower()
            denied_probe = redis('SET', 'feat096:travel-mainplan:pending:fixture-' + uuid.uuid4().hex,
                                 'probe', 'EX', '30')
            evidence['actualPendingWriteRejected'] = denied_probe.startswith('NOPERM')
            if not evidence['outboxWriteAllowed']:
                raise ValueError('Outbox must remain writable')
            if not evidence['actualPendingWriteRejected']:
                raise ValueError('Pending fault must reject a real write')
        else:
            if redis('CONFIG', 'SET', 'min-replicas-to-write', '1') != 'OK':
                raise ValueError('Redis write fault not applied')
            rejected = redis('SET', key, 'probe', 'EX', '30')
            evidence['redisWritesRejected'] = rejected.startswith('NOREPLICAS')
        if not evidence['redisWritesRejected']:
            raise ValueError('Redis did not reject writes')
        direct = case in {'storeDirectWrite', 'storeDirectPendingWrite'}
        body = {'input': v.INPUT, 'contextId': 'store-' + uuid.uuid4().hex, 'stream': False}
        body.update({'agentId': s.TARGETS[0]} if direct else
                    {'targets': [{'agentId': t} for t in s.TARGETS], 'timeoutMillis': 10000})
        status, submission = v.request('http://127.0.0.1:18191/demo/' +
            ('single' if direct else 'batches'), body, v.identity_headers())
        evidence.update(httpStatus=status, submission=submission)
        observed = {}
        if status == 202:
            deadline = time.monotonic() + 15
            while time.monotonic() < deadline:
                _, observed = v.request('http://127.0.0.1:18191' + submission['observationUrl'])
                if observed.get('finished'):
                    break
                time.sleep(.2)
        evidence['observation'] = observed
        scan = s.broker('scan', checkpoint=checkpoint)
        if scan.get('complete') is not True:
            raise ValueError('Incomplete Broker observation')
        evidence['eventsDuringFault'] = scan['events']
    finally:
        restored = redis(*restore_args) == 'OK'
        guard.stdin.close()
        guard.wait(timeout=15)
        guard.stdout.close()
        evidence['redisPolicyRestored'] = restored and redis('CONFIG', 'GET', 'min-replicas-to-write').splitlines() == original
        save_safe(output, evidence, '')
    # Cover recovery too: an unsaved intention must not be sent after fault removal.
    time.sleep(12)
    scan = s.broker('scan', checkpoint=checkpoint)
    if scan.get('complete') is not True:
        raise ValueError('Incomplete recovery observation')
    after = v.execution_counts()
    failure = observed.get('failure') or {}
    checks = {
        'explicitStorageError': observed.get('finished') is True and failure.get('code') in
                               {'OUTBOX_WRITE_FAILED', 'PENDING_WRITE_FAILED', 'STORE_UNAVAILABLE'},
        'notSuccessfulAdmission': observed.get('result') is None,
        'noBusRequestOrDelivery': not any(e['topic'].endswith(('_req', '_deliver')) for e in scan['events']),
        'zeroInvoke': all(before[t]['processId'] == after[t]['processId'] and
                         before[t]['invoked'] == after[t]['invoked'] for t in before),
        'restored': evidence['redisPolicyRestored'],
    }
    evidence.update(checks=checks, passed=all(checks.values()), events=scan['events'],
                    executionBefore=before, executionAfter=after)
    save_safe(output, evidence, '')
