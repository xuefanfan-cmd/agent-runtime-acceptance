"""Independent owned caller Runtime for genuine caller-scope isolation."""
from contextlib import contextmanager
import json, subprocess, sys, socket, uuid, time
from full_stack import process_environment
from case_runtime import require, wait_for


@contextmanager
def caller(c):
    driver=c.s.lifecycle_driver
    env=process_environment(driver.owned('mainplan'))
    identifier='feat096-caller-'+uuid.uuid4().hex[:10]
    port=18290
    with socket.socket() as sock:
        require(sock.connect_ex(('127.0.0.1',port))!=0,'Owned extra caller port unavailable')
    env.update(RUNTIME_SERVICE_ID=identifier,DEMO_SUBMIT_GATE_ENABLED='false')
    logpath=c.s.ROOT/'.run'/f'{identifier}.log'
    proc=None; guard=None; previous=None; applied=None
    try:
        with logpath.open('w') as log:
            proc=subprocess.Popen(['java','-Xms64m','-Xmx512m','-XX:ActiveProcessorCount=2',
                '-Dfeat096.extra.owner='+identifier,'-jar',str(c.s.ROOT/'agent-mainplan/target/travel-callbatch-mainplan-0.1.2.jar'),
                '--spring.profiles.active=bus','--server.port='+str(port)],env=env,cwd=c.s.ROOT,
                stdin=subprocess.DEVNULL,stdout=log,stderr=subprocess.STDOUT,start_new_session=True)
        env.clear()
        code='''import os,signal,select,sys
fd=os.pidfd_open(int(sys.argv[1]))
select.select([sys.stdin],[],[],900)
try:signal.pidfd_send_signal(fd,signal.SIGTERM)
except ProcessLookupError:pass
select.select([],[],[],5)
try:signal.pidfd_send_signal(fd,signal.SIGKILL)
except ProcessLookupError:pass
os.close(fd)
'''
        guard=subprocess.Popen([sys.executable,'-c',code,str(proc.pid)],stdin=subprocess.PIPE,
            stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
        def ready():
            if proc.poll() is not None:return False
            try:
                status,value=c.v.request(f'http://127.0.0.1:{port}/health')
                return status==200 and value.get('agent_loaded') is True
            except (OSError,ValueError):return False
        require(wait_for(ready,bool,115),'Independent real caller failed readiness')
        c.evidence['secondaryCaller']={'serviceId':identifier,'port':port,'pid':proc.pid,'ready':True}
        # RDC validates that caller agents exist before accepting permission maps.
        # Let the real Runtime register first; do not create a fictitious registry row.
        c.s.route(identifier)
        previous=c.binding.local.admin('/agents/'+identifier+'/callable-agents')
        require(isinstance(previous.get('entries'),list),'Real secondary caller permission read required')
        applied=[{'agentId':t} for t in c.targets]
        c.binding.local.admin('/agents/'+identifier+'/callable-agents','PUT',
            {'entries':applied,'expectedRevision':previous['revision']})
        yield f'http://127.0.0.1:{port}'
    finally:
        env.clear()
        if guard:
            guard.stdin.close();guard.wait(timeout=15)
        if proc:
            try:proc.wait(timeout=10)
            except subprocess.TimeoutExpired:proc.kill();proc.wait(timeout=5)
        if previous is not None and applied is not None:
            current=c.binding.local.admin('/agents/'+identifier+'/callable-agents')
            canon=lambda rows:sorted(json.dumps(x,sort_keys=True) for x in rows)
            require(canon(current['entries']) in (canon(applied),canon(previous['entries'])),'Secondary permissions changed externally')
            if canon(current['entries'])==canon(applied):
                c.binding.local.admin('/agents/'+identifier+'/callable-agents','PUT',
                    {'entries':previous['entries'],'expectedRevision':current['revision']})
