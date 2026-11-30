"""Verify persistence configuration and original public query across owned Runtime restart."""
import json
from pathlib import Path
import select
import subprocess
import sys
import time
import uuid

from full_stack import lifecycle, process_environment, verify_owned_environment
from owned_restart import restart
from journey import save_safe, broker_task_witnesses, task_evidence, completed_task_associations


def run(s, v, case, output):
    demo = Path(s.__file__).resolve().parents[1]
    driver = lifecycle(demo)
    env = process_environment(driver.owned('mainplan'))
    try:
        manifest = Path(env['FEAT096_STACK_MANIFEST'])
        owner = json.loads(manifest.read_text())
        if not verify_owned_environment(env, owner, manifest) or not owner.get('infrastructureAcquired'):
            raise ValueError('Owned isolated Redis required')
        original_profiles = env.get('DEMO_PROFILES', 'bus')
    finally:
        env.clear()
    command = ['docker', 'compose', '-f', str(demo / 'bus/compose.yml'),
               'exec', '-T', 'redis', 'redis-cli', '--raw']

    def redis(*args):
        return subprocess.run(command + list(args), check=True, capture_output=True,
                              text=True, timeout=10).stdout.strip()

    original_aof = redis('CONFIG', 'GET', 'appendonly').splitlines()[1]
    original_save = redis('CONFIG', 'GET', 'save').splitlines()[1:]
    original_save = original_save[0] if original_save else ''
    restore = ['CONFIG', 'SET', 'appendonly', original_aof, 'save', original_save]
    evidence = {'case': case, 'passed': False, 'variant': 'successful-original-records',
                'transitions': [], 'redisHostCrashTested': False}
    guard_code = '''import json,select,subprocess,sys
cmd=json.loads(sys.argv[1]);args=json.loads(sys.argv[2])
sys.stdout.write('R');sys.stdout.flush()
try:select.select([sys.stdin],[],[],450)
finally:subprocess.run(cmd+args,stdout=subprocess.DEVNULL,timeout=15)
'''
    guard = subprocess.Popen([sys.executable, '-c', guard_code, json.dumps(command), json.dumps(restore)],
                             stdin=subprocess.PIPE, stdout=subprocess.PIPE)
    try:
        if not select.select([guard.stdout], [], [], 5)[0] or guard.stdout.read(1) != b'R':
            raise ValueError('Persistence configuration restore guard unavailable')
        rdb = case == 'storeRedisRdb'
        if redis('CONFIG', 'SET', 'appendonly', 'no' if rdb else 'yes',
                 'save', '60 1' if rdb else '') != 'OK':
            raise ValueError('Persistence configuration failed')
        evidence['redisConfiguration'] = {
            k: redis('CONFIG', 'GET', k).splitlines()[1:] for k in ('appendonly', 'appendfsync', 'save')}
        old = driver.owned('mainplan')
        restart(driver, demo, 'mainplan', old, evidence['transitions'], profiles='bus,prod')
        env = process_environment(driver.owned('mainplan'))
        evidence['productionProfile'] = env.get('DEMO_PROFILES') == 'bus,prod'
        env.clear()
        checkpoint = s.broker('checkpoint')
        v.IDENTITY_MODE = 'real'
        status, submitted = v.request('http://127.0.0.1:18191/demo/batches', {
            'targets': [{'agentId': t} for t in s.TARGETS], 'input': v.INPUT,
            'contextId': 'persist-' + uuid.uuid4().hex, 'timeoutMillis': 240000},
            v.identity_headers())
        if status != 202:
            raise ValueError('Product submission failed')
        base = 'http://127.0.0.1:18191/demo/batches/' + submitted['parentInvocationId']
        deadline = time.monotonic() + 260
        original = {}
        while time.monotonic() < deadline:
            status, original = v.request(base)
            children = original.get('childResults', [])
            if status == 200 and len(children) == 3 and all(c.get('runtimeState') == 'COMPLETED' for c in children):
                break
            time.sleep(.2)
        before = v.execution_counts()
        initial_scan = s.broker('scan', checkpoint=checkpoint)
        if initial_scan.get('complete') is not True:
            raise ValueError('Initial Broker scan incomplete')
        witnesses = broker_task_witnesses(initial_scan['events'], submitted['parentInvocationId'], list(s.TARGETS))
        tasks = task_evidence(s, v, witnesses, v.identity_headers())
        evidence.update(originalQuery=original, independentTaskWitnesses=witnesses, actualTasks=tasks)
        if len(tasks) != 3 or not all(t['task'].get('status',{}).get('state') == 'TASK_STATE_COMPLETED' for t in tasks):
            raise ValueError('Three original actual completed Tasks required before persistence restart')
        association_ok = completed_task_associations(children, tasks, list(s.TARGETS))
        if rdb and redis('SAVE') != 'OK':
            raise ValueError('Real Redis snapshot failed')
        checkpoint = s.broker('checkpoint')
        evidence.update(originalQuery=original, initialEvents=initial_scan['events'])
        old = driver.owned('mainplan')
        current = restart(driver, demo, 'mainplan', old, evidence['transitions'])
        status, recovered = v.request(base)
        scan = s.broker('scan', checkpoint=checkpoint)
        if scan.get('complete') is not True:
            raise ValueError('Recovery Broker scan incomplete')
        after = v.execution_counts()
        normalized = lambda q: sorted(q.get('childResults', []), key=lambda c: c['childInvocationId'])
        checks = {
            'originalTaskAssociationsQueryable': association_ok,
            'productionProfile': evidence['productionProfile'],
            'newReadyRuntime': current != old and driver.ready('mainplan'),
            'sameOriginalRecords': status == 200 and recovered.get('parentInvocationId') == original['parentInvocationId']
                and normalized(recovered) == normalized(original),
            'noResubmittedBusiness': not any(e['topic'].endswith(('_req', '_deliver')) for e in scan['events']),
            'noNewInvoke': all(before[t]['processId'] == after[t]['processId'] and
                              before[t]['invoked'] == after[t]['invoked'] for t in before),
        }
        config = evidence['redisConfiguration']
        checks['documentedRedisPersistence'] = (config['appendonly'] == ['no'] and bool(config['save'])) if rdb else (
            config['appendonly'] == ['yes'] and config['appendfsync'] in (['everysec'], ['always']))
        evidence.update(checks=checks, passed=all(checks.values()), recoveredQuery=recovered,
                        recoveryEvents=scan['events'])
    finally:
        evidence['redisConfigRestored'] = redis(*restore) == 'OK'
        guard.stdin.close()
        guard.wait(timeout=20)
        guard.stdout.close()
        try:
            if driver.ready('mainplan'):
                restart(driver, demo, 'mainplan', driver.owned('mainplan'), evidence['transitions'], profiles=original_profiles)
            else:
                evidence['passed'] = False
                evidence['fixtureCleanupError'] = 'Owned mainplan is not ready; lifecycle manifest retains PID'
        finally:
            save_safe(output, evidence, '')
