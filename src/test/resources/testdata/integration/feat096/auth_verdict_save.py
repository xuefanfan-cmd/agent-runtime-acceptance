"""Real AUTH rejection arrives while Redis rejects writes; observe Broker committed offsets."""
import json
import select
import subprocess
import sys
import time
import uuid
from pathlib import Path
from full_stack import lifecycle, process_environment, verify_owned_environment
from health_lost import paused_owned_process
from journey import save_safe


def run(s, v, output, buffer_case=False):
    demo = Path(s.__file__).resolve().parents[1]
    driver = lifecycle(demo)
    env = process_environment(driver.owned('mainplan'))
    try:
        manifest = Path(env['FEAT096_STACK_MANIFEST'])
        owner = json.loads(manifest.read_text())
        if not verify_owned_environment(env, owner, manifest) or not owner.get('infrastructureAcquired'):
            raise ValueError('Owned infrastructure required')
    finally:
        env.clear()
    compose = ['docker', 'compose', '-f', str(demo / 'bus/compose.yml'), 'exec', '-T']
    command = compose + ['redis', 'redis-cli', '--raw']
    def redis(*args):
        return subprocess.run(command + list(args),check=True,capture_output=True,text=True,timeout=8).stdout.strip()
    def offsets():
        result = subprocess.run(compose + ['broker','sh','mqadmin','consumerProgress',
            '-n','127.0.0.1:19876','-g','runtime-caller-travel-mainplan',
            '-t','ascend_bus_a2a_resp_out'],check=True,capture_output=True,text=True,timeout=20)
        rows = {}
        for line in result.stdout.splitlines():
            fields = line.split()
            if fields and fields[0] == 'ascend_bus_a2a_resp_out':
                rows[fields[2]] = {'broker':int(fields[3]), 'consumer':int(fields[4])}
        if len(rows) != 8:
            raise ValueError('Committed queue offsets unavailable')
        return rows
    if redis('CONFIG','GET','min-replicas-to-write').splitlines() != ['min-replicas-to-write','0']:
        raise ValueError('Another Redis write fault active')
    evidence = {'case':'bufferWriteFailure' if buffer_case else 'ackAuthVerdictSave', 'passed':False,
                'variant':'real rejection verdict; caller restarted' if buffer_case else 'real rejection verdict; no fabricated allow',
                'transitions':[]}
    restore = ['CONFIG','SET','min-replicas-to-write','0']
    code = """import json,select,subprocess,sys
sys.stdout.write('R');sys.stdout.flush()
try:select.select([sys.stdin],[],[],150)
finally:subprocess.run(json.loads(sys.argv[1])+json.loads(sys.argv[2]),stdout=subprocess.DEVNULL,timeout=10)
"""
    guard = subprocess.Popen([sys.executable,'-c',code,json.dumps(command),json.dumps(restore)],
        stdin=subprocess.PIPE,stdout=subprocess.PIPE)
    try:
        if not select.select([guard.stdout],[],[],5)[0] or guard.stdout.read(1)!=b'R':
            raise ValueError('Redis restoration guard unavailable')
        for target in s.TARGETS:s.route(target)
        v.IDENTITY_MODE = 'unissued'
        before = v.execution_counts()
        checkpoint = s.broker('checkpoint')
        evidence['offsetsBefore'] = offsets()
        with paused_owned_process(driver,'relay',evidence):
            status, submitted = v.request('http://127.0.0.1:18191/demo/batches', {
                'targets':[{'agentId':t} for t in s.TARGETS], 'input':v.INPUT,
                'contextId':'ack-'+uuid.uuid4().hex,'timeoutMillis':300000 if buffer_case else 120000,'stream':False},v.identity_headers())
            if status != 202:raise ValueError('Submission failed')
            parent = submitted['parentInvocationId']
            base = 'http://127.0.0.1:18191/demo/batches/'+parent
            observation_url = 'http://127.0.0.1:18191'+submitted['observationUrl']
            deadline = time.monotonic()+12
            while time.monotonic()<deadline:
                status, original = v.request(base)
                if status==200 and len(original.get('childResults',[]))==3:break
                time.sleep(.1)
            scan = s.broker('scan',checkpoint=checkpoint)
            requests = [e for e in scan['events'] if e['topic'].endswith('_req')]
            ids = {e.get('correlationId') for e in requests}
            _, observation = v.request(observation_url)
            ready = (scan.get('complete') is True and len(ids)==3 and status==200
                and len(original.get('childResults',[]))==3 and not observation.get('finished')
                and all(e.get('eventType')=='A2A_CALL_AUTH_REQUEST' and e.get('parentInvocationId')==parent for e in requests)
                and not any(e.get('eventType')=='A2A_AUTH_VERDICT' for e in scan['events']))
            evidence.update(originalQuery=original,preFaultEvents=scan['events'],windowProven=ready,submission=submitted)
            if not ready:raise ValueError('Real AUTH pending window not reached')
            if buffer_case:
                from owned_restart import restart
                old_pid = driver.owned('mainplan')
                new_pid = restart(driver,demo,'mainplan',old_pid,evidence['transitions'])
                evidence.update(oldCallerPid=old_pid,newCallerPid=new_pid)
                status, after_restart = v.request(base)
                observation_status, _ = v.request(observation_url)
                evidence.update(queryAfterRestart=after_restart,originalObservationStatus=observation_status)
                if status!=200 or observation_status!=404:
                    raise ValueError('New caller must preserve query and lose process-local original future')
            if redis('CONFIG','SET','min-replicas-to-write','1')!='OK':raise ValueError('Redis fault failed')
            probe = redis('SET','feat096:fault-probe:'+uuid.uuid4().hex,'probe','EX','30')
            evidence['realRedisWriteRejected'] = probe.startswith('NOREPLICAS')
            if not evidence['realRedisWriteRejected']:raise ValueError('Redis write unexpectedly accepted')
        deadline = time.monotonic()+15
        while time.monotonic()<deadline:
            scan=s.broker('scan',checkpoint=checkpoint)
            verdicts=[e for e in scan['events'] if e.get('eventType')=='A2A_AUTH_VERDICT' and e.get('correlationId') in ids]
            if len({e.get('correlationId') for e in verdicts})==3:break
            time.sleep(.2)
        if scan.get('complete') is not True or len({e.get('correlationId') for e in verdicts})!=3:
            raise ValueError('Three real verdicts not observed')
        evidence['verdicts']=verdicts
        # Allow actual caller polling/commit to become visible while the fault remains active.
        time.sleep(2)
        committed=offsets()
        status,during=v.request(base)
        _,observation=v.request(observation_url)
        evidence.update(offsetsDuringFault=committed,queryDuringFault=during,observationDuringFault=observation)
        if status!=200:raise ValueError('Query unavailable during write-only fault')
        evidence['committedVerdictsWhileStoreReadOnly']=[e['correlationId'] for e in verdicts
            if committed[str(e['queue'])]['consumer']>e['offset']]
    finally:
        evidence['redisRestored']=redis(*restore)=='OK'
        guard.stdin.close();guard.wait(timeout=15);guard.stdout.close()
        save_safe(output,evidence,'')
    from owned_restart import restart
    # The contract requires reconsumption of uncommitted verdicts; it does not
    # prescribe in-process retry within 15 seconds. Rejoin from committed offsets.
    evidence['recoveryMode'] = 'owned caller restart after Redis write restoration'
    restart(driver,demo,'mainplan',driver.owned('mainplan'),evidence['transitions'])
    deadline=time.monotonic()+15
    while time.monotonic()<deadline:
        status,recovered=v.request(base)
        if status==200 and all(c.get('runtimeState') in {'FAILED','REJECTED'} for c in recovered.get('childResults',[])):break
        time.sleep(.2)
    scan=s.broker('scan',checkpoint=checkpoint)
    if scan.get('complete') is not True:raise ValueError('Recovery scan incomplete')
    after=v.execution_counts()
    checks={
        'unpersistedVerdictsNotCommitted': not evidence['committedVerdictsWhileStoreReadOnly'],
        'originalRejectionsRecover':status==200 and len(recovered.get('childResults',[]))==3
            and all(c.get('runtimeState') in {'FAILED','REJECTED'} for c in recovered['childResults']),
        'noBusinessRequestOrDelivery':not any(e.get('eventType')=='A2A_CALL_REQUESTED' or e['topic'].endswith('_deliver') for e in scan['events']),
        'zeroInvoke':all(before[t]['processId']==after[t]['processId'] and before[t]['invoked']==after[t]['invoked'] for t in before),
        'redisRestored':evidence['redisRestored'],
    }
    evidence.update(checks=checks,passed=all(checks.values()),recoveredQuery=recovered,events=scan['events'])
    save_safe(output,evidence,'')
