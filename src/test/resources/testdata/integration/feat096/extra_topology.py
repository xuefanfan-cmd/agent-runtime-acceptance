"""Launch extra real travel demo JVMs for 64 distinct targets or one replica.

Only process handles created by this fixture are stopped. Tokens remain in the
inherited environment; readiness and registration come from the real Runtime.
"""
from contextlib import contextmanager
import concurrent.futures
import json
import os
from pathlib import Path
import socket
import subprocess
import sys
import time
import uuid
from case_runtime import require, wait_for
from full_stack import process_environment
from owned_restart import restart


@contextmanager
def topology(c, count64=False):
    def same_entries(left,right):
        return sorted(left or [],key=lambda x:json.dumps(x,sort_keys=True)) == sorted(right or [],key=lambda x:json.dumps(x,sort_keys=True))
    local=c.binding.local
    driver=local.owned()
    source=process_environment(driver.owned('trip'))
    caller=process_environment(driver.owned('mainplan'))
    original_limit=int(caller.get('BATCH_MAX_SIZE','16'))
    capacity_keys=('BATCH_MAX_CONCURRENCY','BATCH_PER_AGENT_QUOTA','BATCH_QUEUE_TIMEOUT')
    original_capacity={key:caller.get(key) for key in capacity_keys}
    caller.clear()
    identifier=uuid.uuid4().hex[:10]
    targets=c.targets+[f'feat096-extra-{identifier}-{i:02d}' for i in range(61)] if count64 else c.targets
    definitions=list(zip(targets[3:],range(18200,18261))) if count64 else [(c.targets[0],18200)]
    jar=c.s.ROOT/'agent-trip/target/travel-callbatch-trip-0.1.2.jar'
    processes=[]
    logs=[]
    permission=None
    applied=None
    role_permission=None
    role_applied=None
    changed_limit=False
    guard=None
    try:
        require(jar.is_file(),'Real travel trip JAR required')
        if count64:
            available = next((int(line.split()[1]) for line in Path('/proc/meminfo').read_text().splitlines()
                              if line.startswith('MemAvailable:')), 0)
            require(available >= 6 * 1024 * 1024,
                    '64 independent Runtime contexts require 6 GiB free for bounded grouped JVMs')
        require(original_limit in {16,64},'Original documented max size must be restorable')
        for _,port in definitions:
            with socket.socket() as sock:
                sock.settimeout(.2)
                require(sock.connect_ex(('127.0.0.1',port))!=0,'Extra topology port occupied')
        if count64:
            permission=local.admin('/agents/travel-mainplan/callable-agents')
            require(isinstance(permission.get('entries'),list),'Real direct permission baseline required')
            changed_limit=True
            restart(driver,c.s.ROOT,'mainplan',driver.owned('mainplan'),
                    c.evidence.setdefault('transitions',[]),batch_max_size=64,
                    capacity=dict(zip(capacity_keys,(64,2,30000))))
        # Parent-death guard receives PIDs over stdin, records none on disk.
        code="""import os,select,signal,sys,time
pids=[]
deadline=time.monotonic()+900
try:
 while time.monotonic()<deadline:
  if select.select([sys.stdin],[],[],1)[0]:
   line=sys.stdin.readline()
   if not line:break
   pids.append(os.pidfd_open(int(line)))
finally:
 for fd in pids:
  try:signal.pidfd_send_signal(fd,signal.SIGTERM)
  except ProcessLookupError:pass
 if pids:select.select([],[],[],5)
 for fd in pids:
  try:signal.pidfd_send_signal(fd,signal.SIGKILL)
  except ProcessLookupError:pass
  os.close(fd)
"""
        guard=subprocess.Popen([sys.executable,'-c',code],stdin=subprocess.PIPE,
                               stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL,text=True)
        groups=[definitions[i:i+8] for i in range(0,len(definitions),8)] if count64 else [[d] for d in definitions]
        instance_processes=[]
        for group in groups:
            target,port=group[0]
            env=dict(source,RUNTIME_SERVICE_ID=target,DEMO_LOG_DIR=str(c.s.ROOT/'.run'),
                     DEMO_TEST_CONTROLS='true')
            if count64:
                env.update(DEMO_EXTRA_CONTEXT_COUNT=str(len(group)),DEMO_EXTRA_AGENT_PREFIX=f'feat096-extra-{identifier}-',
                    DEMO_EXTRA_AGENT_START=str(port-18200),DEMO_EXTRA_PORT_START=str(port))
            log=(c.s.ROOT/'.run'/f'extra-{identifier}-{port}.log').open('w')
            logs.append(log)
            proc=subprocess.Popen(['java','-Xms64m','-Xmx512m' if count64 else '-Xmx192m',
                '-Xss256k','-XX:+UseSerialGC','-XX:ActiveProcessorCount=2',
                '-Dfeat096.extra.owner='+identifier,'-jar',str(jar),'--spring.profiles.active=bus',
                *([] if count64 else ['--server.port='+str(port)])],env=env,cwd=c.s.ROOT,stdin=subprocess.DEVNULL,
                stdout=log,stderr=subprocess.STDOUT,start_new_session=True)
            processes.append(proc)
            instance_processes.extend([proc]*len(group))
            guard.stdin.write(str(proc.pid)+'\n');guard.stdin.flush()
            env.clear()
        startup_deadline=time.monotonic()+360
        def check(definition):
            target,port=definition
            def read():
                try:
                    status,body=c.v.request(f'http://127.0.0.1:{port}/health')
                    return status==200 and body.get('process_up') is True and body.get('agent_loaded') is True
                except (OSError,ValueError):return False
            return wait_for(read,bool,max(0,startup_deadline-time.monotonic()))
        with concurrent.futures.ThreadPoolExecutor(max_workers=16) as pool:
            ready=list(pool.map(check,definitions))
        require(all(ready),'Real extra topology did not become ready')
        for target,port in definitions:
            c.s.route(target)
            if count64:c.s.PORTS[target]=port
        if count64:
            # Grant only after all actual targets have registered with RDC.
            applied=permission['entries']+[{'agentId':t} for t,_ in definitions]
            local.admin('/agents/travel-mainplan/callable-agents','PUT',
                {'entries':applied,'expectedRevision':permission['revision']})
            role_permission=local.admin('/roles/feat096-traveler/agents')
            role_applied=role_permission['entries']+[{'agentId':t} for t,_ in definitions]
            local.admin('/roles/feat096-traveler/agents','PUT',
                {'entries':role_applied,'expectedRevision':role_permission['revision']})
        c.evidence['extraTopology']={'owner':identifier,'instances':[{'agentId':t,'port':p,
            'pid':proc.pid} for (t,p),proc in zip(definitions,instance_processes)],'allReady':True,
            'processCount':len(processes),'independentRuntimeContexts':len(definitions)}
        yield targets
    finally:
        source.clear()
        if guard:
            guard.stdin.close()
            guard.wait(timeout=15)
        for proc in processes:
            try:proc.wait(timeout=10)
            except subprocess.TimeoutExpired:
                proc.kill();proc.wait(timeout=5)
        for log in logs:log.close()
        try:
            if changed_limit:
                restart(driver,c.s.ROOT,'mainplan',driver.owned('mainplan'),
                        c.evidence.setdefault('transitions',[]),batch_max_size=original_limit,capacity=original_capacity)
        finally:
            if role_permission is not None:
                current=local.admin('/roles/feat096-traveler/agents')
                if same_entries(current.get('entries'),role_applied):
                    local.admin('/roles/feat096-traveler/agents','PUT',
                        {'entries':role_permission['entries'],'expectedRevision':current['revision']})
                elif not same_entries(current.get('entries'),role_permission['entries']):
                    raise ValueError('Role permissions changed externally; refusing overwrite')
            if permission is not None:
                current=local.admin('/agents/travel-mainplan/callable-agents')
                if same_entries(current.get('entries'),applied):
                    local.admin('/agents/travel-mainplan/callable-agents','PUT',
                        {'entries':permission['entries'],'expectedRevision':current['revision']})
                elif not same_entries(current.get('entries'),permission['entries']):
                    raise ValueError('Permissions changed externally; refusing topology grant overwrite')
