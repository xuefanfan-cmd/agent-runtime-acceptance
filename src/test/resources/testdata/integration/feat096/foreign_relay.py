"""Owned actual Relay subscribed to the foreign tenant for approval isolation."""
from contextlib import contextmanager
from pathlib import Path
import subprocess,sys,uuid
from case_runtime import require,wait_for
from full_stack import process_environment

@contextmanager
def relay(c,tenant):
    env=process_environment(c.s.lifecycle_driver.owned('relay'))
    identifier='feat096-foreign-'+uuid.uuid4().hex[:10]
    env.update(AGENT_BUS_TENANT=tenant,AGENT_BUS_EVENT_BUS_SERVICE_ID=identifier)
    sys.path.insert(0,str(c.s.ROOT/'scripts'))
    from relay_classpath import launch
    jar=Path(env['SUT_M2_REPO'])/'com/openjiuwen/event-bus-relay/0.1.4/event-bus-relay-0.1.4.jar'
    logpath=c.s.ROOT/'.run'/f'{identifier}.log'
    proc=None;guard=None
    try:
        with logpath.open('w') as log:
            proc=subprocess.Popen(['java','-Xms64m','-Xmx384m','-XX:ActiveProcessorCount=2',
                '-Dfeat096.extra.owner='+identifier,*launch(jar,c.s.ROOT),
                '--spring.profiles.active=eventbus','--spring.config.additional-location=file:'+str(c.s.ROOT/'config/relay.yml'),
                '--server.port=18296','--agent-bus.producer-group='+identifier],env=env,cwd=c.s.ROOT,
                stdin=subprocess.DEVNULL,stdout=log,stderr=subprocess.STDOUT)
        env.clear()
        guard=subprocess.Popen([sys.executable,'-c',
            'import os,sys,select,signal;fd=os.pidfd_open(int(sys.argv[1]));select.select([sys.stdin],[],[],180);signal.pidfd_send_signal(fd,signal.SIGKILL)',
            str(proc.pid)],stdin=subprocess.PIPE,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
        require(wait_for(lambda:proc.poll() is None and 'Started ' in logpath.read_text(errors='replace'),bool,90),
            'Actual foreign-tenant Relay must start')
        c.evidence['foreignTenantRelay']={'pid':proc.pid,'tenant':tenant,'serviceId':identifier,'started':True}
        yield logpath
    finally:
        env.clear()
        if proc and proc.poll() is None:
            proc.terminate()
            try:proc.wait(timeout=30)
            except subprocess.TimeoutExpired:proc.kill();proc.wait(timeout=5)
        if guard:guard.stdin.close();guard.wait(timeout=5)
