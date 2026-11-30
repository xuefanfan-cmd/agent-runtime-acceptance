"""Restart an explicitly owned fixture process without persisting its environment."""
import json
import subprocess
import sys
import uuid
from pathlib import Path

from full_stack import (process_environment, reconcile_restart, save_ownership,
                        verify_owned_environment)


def restart(driver, demo, role, expected_pid, transitions, profiles=None, buffer_diagnostics=None, batch_max_size=None,
            capacity=None, approval_ttl=None, nameserver=None, response_timeout=None,
            submit_gate=None, repair_interval=None, crash=False, rdc_auth_enabled=None, stream_ref_ttl=None,
            callee_limit=None, lane_limit=None, model_base=None, database_port=None, reject_all=False):
    if driver.owned(role) != expected_pid or not driver.ready(role):
        raise ValueError('Ready original owned process required')
    environment = process_environment(expected_pid)
    try:
        if lane_limit is not None:
            if role!='trip' or lane_limit not in {0,1}:raise ValueError('Bounded real lane settings required')
            for lane in ('PAYLOAD','BRIDGE','PROJECTION'):
                key='OPENJIUWEN_SERVICE_BUS_CONSUMER_TUNING_'+lane+'MAXINFLIGHT'
                if lane_limit:environment[key]='1'
                else:environment.pop(key,None)
        if database_port is not None:
            if role!='rdc' or database_port not in {15496,15497}:raise ValueError('Owned database ports only')
            environment['DEMO_RDC_DATABASE_PORT']=str(database_port)
        if model_base is not None:
            if role != 'trip' or not model_base.startswith(('http://','https://')):
                raise ValueError('Owned trip model observation base required')
            environment['LLM_API_BASE']=model_base
        if callee_limit is not None:
            if role not in {'trip','hotel'} or callee_limit not in {0,1,2}:
                raise ValueError('Only bounded owned callee task limits supported')
            key='OPENJIUWEN_SERVICE_CONCURRENCY_MAXCONCURRENTTASKS'
            if callee_limit:environment[key]=str(callee_limit)
            else:environment.pop(key,None)
        if reject_all:
            if role!='hotel':raise ValueError('Only owned hotel zero-capacity rejection supported')
            environment['OPENJIUWEN_SERVICE_CONCURRENCY_MAXCONCURRENTTASKS']='0'
        if stream_ref_ttl is not None:
            if role != 'trip' or stream_ref_ttl not in {0,30}:
                raise ValueError('Only bounded owned trip stream TTL supported')
            if stream_ref_ttl:
                environment['DEMO_STREAM_REF_TTL_SECONDS'] = str(stream_ref_ttl)
            else:
                environment.pop('DEMO_STREAM_REF_TTL_SECONDS',None)
        if rdc_auth_enabled is not None:
            if role != 'rdc' or not isinstance(rdc_auth_enabled,bool):
                raise ValueError('Only owned RDC authorization switch supported')
            environment['OPENJIUWEN_AUTHORIZATION_ENABLED'] = str(rdc_auth_enabled).lower()
        if submit_gate is not None:
            if role != 'mainplan' or not isinstance(submit_gate, bool):
                raise ValueError('Only owned caller demo gate supported')
            environment['DEMO_SUBMIT_GATE_ENABLED'] = str(submit_gate).lower()
        if repair_interval is not None:
            if role != 'mainplan' or repair_interval not in {5,300}:
                raise ValueError('Only bounded caller repair interval supported')
            environment['OPENJIUWEN_SERVICE_BUS_CONSUMER_TUNING_REPAIRINTERVAL'] = str(repair_interval)+'s'
        if response_timeout is not None:
            if role != 'mainplan' or response_timeout not in {60000, 240000}:
                raise ValueError('Only bounded caller response budgets supported')
            environment['AGENT_BUS_RESPONSE_TIMEOUT_MS'] = str(response_timeout)
        if nameserver is not None:
            if role != 'mainplan' or nameserver not in {'127.0.0.1:19876','127.0.0.1:21976'}:
                raise ValueError('Only owned real Broker proxy routes supported')
            environment['AGENT_BUS_NAMESERVER']=nameserver
        if approval_ttl is not None:
            if role != 'relay' or not 1 <= int(approval_ttl) <= 86400:
                raise ValueError('Bounded real Relay approval TTL required')
            environment['DEMO_APPROVAL_TTL_SECONDS'] = str(approval_ttl)
        if capacity is not None:
            allowed = {'BATCH_MAX_CONCURRENCY', 'BATCH_PER_AGENT_QUOTA', 'BATCH_QUEUE_TIMEOUT'}
            if role != 'mainplan' or set(capacity) != allowed:
                raise ValueError('Only documented caller capacity settings may be changed')
            for key, value in capacity.items():
                if value is None:
                    environment.pop(key, None)
                elif not str(value).isdecimal() or not 0 < int(value) <= 300000:
                    raise ValueError('Invalid bounded capacity setting')
                else:
                    environment[key] = str(value)
        if batch_max_size is not None:
            if role != 'mainplan' or batch_max_size not in {16, 64}:
                raise ValueError('Only documented caller batch limit variants are supported')
            environment['BATCH_MAX_SIZE'] = str(batch_max_size)
        if profiles is not None:
            if role != 'mainplan' or profiles not in {'bus', 'bus,prod'}:
                raise ValueError('Only owned mainplan persistence-profile verification is supported')
            environment['DEMO_PROFILES'] = profiles
        if buffer_diagnostics is not None:
            if role != 'mainplan' or buffer_diagnostics not in {0, 15, 300}:
                raise ValueError('Only bounded caller buffer diagnostics are supported')
            if buffer_diagnostics == 0:
                environment.pop('SPRING_APPLICATION_JSON', None)
            else:
                if environment.get('SPRING_APPLICATION_JSON'):
                    raise ValueError('Do not overwrite an existing application override')
                environment['SPRING_APPLICATION_JSON'] = json.dumps({
                    'logging.level.com.openjiuwen.service.bus.consumer.caller.AgentBusCallerResponseLifecycle': 'DEBUG',
                    'openjiuwen.service.bus.consumer.pending-response.buffer-ttl-seconds': buffer_diagnostics})
        manifest = Path(environment.get('FEAT096_STACK_MANIFEST', ''))
        if not manifest.is_file():
            raise ValueError('Original process lacks full-stack ownership manifest')
        evidence = json.loads(manifest.read_text(encoding='utf-8'))
        if (evidence.get('fixture') != 'FEAT096_FULL_STACK' or evidence.get('state') != 'ready'
                or evidence.get('demo') != str(demo.resolve())
                or evidence.get('roles', {}).get(role) != expected_pid
                or not verify_owned_environment(environment, evidence, manifest)
                or evidence.get('pendingRestarts')):
            raise ValueError('Restart ownership prerequisite mismatch')
        restart_id = str(uuid.uuid4())
        evidence.setdefault('pendingRestarts', {})[role] = {'oldPid': expected_pid, 'id': restart_id}
        save_ownership(manifest, evidence)
        environment['FEAT096_RESTART_ID'] = restart_id
        try:
            for action, timeout in [('crash' if crash else 'stop', 90), ('start', 115)]:
                if action == 'start' and driver.owned(role):
                    raise ValueError('Original role still running')
                result = subprocess.run([sys.executable, str(demo / 'scripts/run.py'), action,
                                         '--role', role], env=environment, stdout=subprocess.DEVNULL,
                                        stderr=subprocess.DEVNULL, timeout=timeout)
                transitions.append({'action': action, 'exitCode': result.returncode})
                if result.returncode:
                    raise ValueError('Owned restart lifecycle failed')
                if action == 'crash':
                    import time
                    deadline = time.monotonic() + 10
                    while driver.alive(expected_pid) and time.monotonic() < deadline:
                        time.sleep(.1)
                    if driver.alive(expected_pid):
                        raise ValueError('Owned caller crash did not terminate original process')
        finally:
            # Even a readiness failure must hand the newly created PID to teardown.
            # If the test is killed, teardown performs the same reconciliation.
            reconcile_restart(driver, role, expected_pid, evidence, manifest)
        current = driver.owned(role)
        if not current or current == expected_pid or not driver.ready(role):
            raise ValueError('Replacement process not ready')
        return current
    finally:
        environment.clear()
