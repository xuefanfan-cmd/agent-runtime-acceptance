"""Delay real pending recovery with a Redis command ACL; use original Relay responses."""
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
from owned_restart import restart


def run(s, v, output, case='bufferMatchAfterRestart'):
    demo = Path(s.__file__).resolve().parents[1]
    driver = lifecycle(demo)
    env = process_environment(driver.owned('mainplan'))
    try:
        manifest = Path(env['FEAT096_STACK_MANIFEST'])
        owner = json.loads(manifest.read_text())
        if not verify_owned_environment(env, owner, manifest) or not owner.get('infrastructureAcquired'):
            raise ValueError('Owned infrastructure required')
        if env.get('SPRING_APPLICATION_JSON'):
            raise ValueError('Existing application override must not be replaced')
    finally:
        env.clear()
    compose = ['docker', 'compose', '-f', str(demo / 'bus/compose.yml'), 'exec', '-T']
    command = compose + ['redis', 'redis-cli', '--raw']
    def redis(*args):
        return subprocess.run(command + list(args), check=True, capture_output=True,
                              text=True, timeout=8).stdout.strip()
    if redis('ACL', 'DRYRUN', 'default', 'SMEMBERS', 'feat096:fixture-probe') != 'OK':
        raise ValueError('Existing Redis command ACL cannot be overwritten')
    restore = ['ACL', 'SETUSER', 'default', '+smembers']
    expiry_case=case in {'bufferTtlDeadLetter','bufferDeadLetterFailure'}
    write_fault=case=='bufferDeadLetterFailure'
    if write_fault:
        for operation in ('SET','HSET','XADD','LPUSH','RPUSH','SADD'):
            if redis('ACL','DRYRUN','default',operation,'feat096:fixture-probe','probe') not in {'OK'} and operation=='SET':
                raise ValueError('Existing Redis write permission must remain restorable')
        restore.extend(['+set','+hset','+xadd','+lpush','+rpush','+sadd'])
    code = """import json,select,subprocess,sys
sys.stdout.write('R');sys.stdout.flush()
try:select.select([sys.stdin],[],[],180)
finally:subprocess.run(json.loads(sys.argv[1])+json.loads(sys.argv[2]),stdout=subprocess.DEVNULL,timeout=10)
"""
    guard = subprocess.Popen([sys.executable, '-c', code, json.dumps(command), json.dumps(restore)],
                             stdin=subprocess.PIPE, stdout=subprocess.PIPE)
    evidence = {'case': case, 'passed': False, 'transitions': []}
    configured = False
    try:
        if not select.select([guard.stdout], [], [], 5)[0] or guard.stdout.read(1) != b'R':
            raise ValueError('ACL recovery guard unavailable')
        for target in s.TARGETS:
            s.route(target)
        before = v.execution_counts()
        checkpoint = s.broker('checkpoint')
        v.IDENTITY_MODE = 'unissued'
        with paused_owned_process(driver, 'relay', evidence):
            status, submitted = v.request('http://127.0.0.1:18191/demo/batches', {
                'targets': [{'agentId': t} for t in s.TARGETS], 'input': v.INPUT,
                'contextId': 'buffer-match-' + uuid.uuid4().hex, 'timeoutMillis': 300000,
                'stream': False}, v.identity_headers())
            if status != 202:
                raise ValueError('Original submission failed')
            evidence['submission'] = submitted
            base = 'http://127.0.0.1:18191' + submitted['queryUrl']
            deadline = time.monotonic() + 12
            while time.monotonic() < deadline:
                status, original = v.request(base)
                if status == 200 and len(original.get('childResults', [])) == 3:
                    break
                time.sleep(.2)
            scan = s.broker('scan', checkpoint=checkpoint)
            requests = [e for e in scan['events'] if e.get('eventType') == 'A2A_CALL_AUTH_REQUEST'
                        and e.get('parentInvocationId') == submitted['parentInvocationId']]
            ids = {e['correlationId'] for e in requests}
            if len(ids) != 3 or scan.get('complete') is not True or status != 200:
                raise ValueError('Original real AUTH window missing')
            evidence['originalQuery'] = original
            old = driver.owned('mainplan')
            new = restart(driver, demo, 'mainplan', old, evidence['transitions'], buffer_diagnostics=15 if expiry_case else 300)
            configured = True
            status, after_restart = v.request(base)
            local, _ = v.request('http://127.0.0.1:18191' + submitted['observationUrl'])
            evidence.update(oldCallerPid=old, newCallerPid=new, queryAfterRestart=after_restart,
                            originalObservationStatus=local)
            if status != 200 or local != 404:
                raise ValueError('Original query must survive with no original future')
            if redis('ACL', 'SETUSER', 'default', '-smembers') != 'OK':
                raise ValueError('Recovery read barrier failed')
            evidence['actualRecoveryReadDenied'] = redis('SMEMBERS', 'feat096:fixture-probe').startswith('NOPERM')
            evidence['bufferWriteAvailable'] = redis('SET', 'feat096:fixture-probe:' + uuid.uuid4().hex,
                                                     'probe', 'EX', '30') == 'OK'
            if not evidence['actualRecoveryReadDenied'] or not evidence['bufferWriteAvailable']:
                raise ValueError('Read-only recovery fault prerequisites missing')
        deadline = time.monotonic() + 15
        log = demo / '.run/mainplan.log'
        while time.monotonic() < deadline:
            scan = s.broker('scan', checkpoint=checkpoint)
            verdicts = [e for e in scan['events'] if e.get('eventType') == 'A2A_AUTH_VERDICT'
                        and e.get('correlationId') in ids]
            lines = log.read_text(encoding='utf-8', errors='replace').splitlines()
            buffered = [line for line in lines if 'Buffered unmatched Agent Bus response' in line
                        and any('correlationId=' + i in line or 'corr=' + i in line for i in ids)]
            buffered_ids = {i for i in ids if any('correlationId=' + i in line or 'corr=' + i in line
                                                 for line in buffered)}
            recovery_denied = any('Pending recovery pass failed' in line for line in lines) and any('NOPERM' in line for line in lines)
            if len(verdicts) == 3 and buffered_ids == ids and recovery_denied:
                break
            time.sleep(.25)
        evidence.update(verdicts=verdicts, bufferedLogs=buffered, recoveryBarrierObserved=recovery_denied)
        if len(verdicts) != 3 or buffered_ids != ids or not recovery_denied or scan.get('complete') is not True:
            raise ValueError('Original responses must be buffered while recovery reads fail')
        result = subprocess.run(compose + ['broker', 'sh', 'mqadmin', 'consumerProgress', '-n',
            '127.0.0.1:19876', '-g', 'runtime-caller-travel-mainplan', '-t', 'ascend_bus_a2a_resp_out'],
            check=True, capture_output=True, text=True, timeout=20)
        offsets = {}
        for line in result.stdout.splitlines():
            f = line.split()
            if f and f[0] == 'ascend_bus_a2a_resp_out':
                offsets[f[2]] = int(f[4])
        if len(offsets) != 8:
            raise ValueError('Actual consumer offsets unavailable')
        evidence['offsetsBeforeMatch'] = offsets
        evidence['committedBeforeMatch'] = [e['correlationId'] for e in verdicts
                                            if offsets[str(e['queue'])] > e['offset']]
        if expiry_case:
            status,diagnostics=v.request('http://127.0.0.1:18191/demo/response-buffer')
            rows=[row for row in diagnostics.get('writes',[]) if row.get('correlationId') in ids]
            evidence['actualBufferWrites']=rows
            if status!=200 or {row['correlationId'] for row in rows}!=ids:
                raise ValueError('Actual public buffer operation observation required')
            if write_fault:
                answer=redis('ACL','SETUSER','default','-set','-hset','-xadd','-lpush','-rpush','-sadd')
                evidence['deadLetterWriteCommandsDenied']=answer=='OK' and redis('SET','feat096:fixture-probe','probe').startswith('NOPERM')
                if not evidence['deadLetterWriteCommandsDenied']:raise ValueError('Dead-letter write ACL fault not armed')
            deadline=max(row['atMillis']+row['ttlMillis'] for row in rows)/1000+3
            while time.time()<deadline:time.sleep(.2)
            status,diagnostics=v.request('http://127.0.0.1:18191/demo/response-buffer')
            evidence['bufferTtlElapsed']={row['correlationId']:time.time()*1000>row['atMillis']+row['ttlMillis'] for row in rows}
            evidence['deadLetterCalls']=[row for row in diagnostics.get('deadLetters',[]) if row.get('correlationId') in ids]
            evidence['deadLetterCallCount']=len(evidence['deadLetterCalls'])
            # SPI invocation is not proof of a durable dead-letter record.
            # The sampled consumer offsets precede TTL; do not reuse them as
            # evidence about acknowledgements after the failed transfer.
            evidence['notEvaluatedChecks']={
                'reliableDeadLetterWithOriginalAssociation':
                    'TBD-05: public durable dead-letter record and original-correlation observation unavailable.',
                'ackAfterTtlTransfer':
                    'Post-TTL transfer/commit observation is required; pre-TTL offsets prove only pre-TTL no-ACK.'}
            evidence['deadLetterObservationLimit']='Dead-letter calls alone establish neither durable persistence nor post-TTL acknowledgement behavior.'
    finally:
        evidence['recoveryReadRestored'] = redis(*restore) == 'OK'
        guard.stdin.close()
        guard.wait(timeout=15)
        guard.stdout.close()
        save_safe(output, evidence, '')
        if configured:
            # Restore original launch settings even if an observation failed.
            restart(driver, demo, 'mainplan', driver.owned('mainplan'), evidence['transitions'], buffer_diagnostics=0)
    deadline = time.monotonic() + 15
    recovered = {}
    while time.monotonic() < deadline:
        status, recovered = v.request(base)
        if status == 200 and len(recovered.get('childResults', [])) == 3 and all(
                c.get('runtimeState') in {'FAILED', 'REJECTED'} for c in recovered['childResults']):
            break
        time.sleep(.25)
    scan = s.broker('scan', checkpoint=checkpoint)
    if scan.get('complete') is not True:
        raise ValueError('Final Broker scan incomplete')
    after = v.execution_counts()
    checks = {
        'notCommittedBeforeMatch': not evidence['committedBeforeMatch'],
        'originalRejectionsRecover': status == 200 and len(recovered.get('childResults', [])) == 3
            and {c['childInvocationId'] for c in recovered['childResults']} ==
                {c['childInvocationId'] for c in evidence['originalQuery']['childResults']}
            and all(c.get('runtimeState') in {'FAILED', 'REJECTED'} for c in recovered['childResults']),
        'noBusinessRequestOrDelivery': not any(e.get('eventType') == 'A2A_CALL_REQUESTED'
            or e['topic'].endswith('_deliver') for e in scan['events']),
        'zeroInvoke': all(before[t]['processId'] == after[t]['processId']
            and before[t]['invoked'] == after[t]['invoked'] for t in before),
        'recoveryReadRestored': evidence['recoveryReadRestored'],
    }
    if expiry_case:
        checks={
            'originalResponsesTtlElapsed':all(evidence.get('bufferTtlElapsed',{}).values()) and len(evidence.get('bufferTtlElapsed',{}))==3,
            'notCommittedBeforeTtlTransfer':not evidence['committedBeforeMatch'],
            'recoveryReadRestored':evidence['recoveryReadRestored'],
        }
        if write_fault:
            checks['writeFaultActuallyArmed']=evidence.get('deadLetterWriteCommandsDenied') is True
        evidence['blockingObservation']='Original unmatched responses acknowledged before TTL/match' if evidence['committedBeforeMatch'] else None
    evidence.update(checks=checks, recoveredQuery=recovered)
    from acceptance_policy import finalize
    finalize(evidence)
    save_safe(output, evidence, '')
