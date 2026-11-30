"""Consume approved EXEC on a second real Relay sharing durable approval storage."""
import subprocess,sys,time,uuid
from pathlib import Path
from case_runtime import Case,require,wait_for
from full_stack import process_environment
from health_lost import paused_owned_process
from protocol_cases import approve,inject

def run(s,v,name,output):
    with Case(s,v,name,output) as c:
        c.inject_queue=0  # verified clean committed queue; preserve older fault evidence on other queues
        c.baseline()
        target=c.targets[0];parent=c.id+'-parent';child=c.id+'-child'
        correlation=approve(c,target,parent,child)
        original_auth=[e for e in c.scan() if e['topic'].endswith('_req')
                       and e.get('correlationId')==correlation]
        require(original_auth,'Original AUTH offset required before replica switch')
        def committed():
            offsets=c.binding.local.call('consumerOffsets',
                {'topic':'ascend_bus_a2a_req','group':'feat096-relay'})
            return all(any(q['queue']==e['queue'] and q['consumerOffset']>e['offset']
                           for q in offsets['queues']) for e in original_auth)
        require(wait_for(committed,bool,30),'Original AUTH must commit before replica switch')
        c.evidence['originalAuthCommittedBeforeSwitch']=True
        driver=s.lifecycle_driver
        original=driver.owned('relay');env=process_environment(original)
        identifier='feat096-relay-switch-'+uuid.uuid4().hex[:10]
        jar=Path(env['SUT_M2_REPO'])/'com/openjiuwen/event-bus-relay/0.1.4/event-bus-relay-0.1.4.jar'
        sys.path.insert(0,str(s.ROOT/'scripts'))
        from relay_classpath import launch
        relay_launch=launch(jar,s.ROOT)
        logpath=s.ROOT/'.run'/f'{identifier}.log';proc=None;guard=None
        try:
            with paused_owned_process(driver,'relay',c.evidence):
                with logpath.open('w') as log:
                    proc=subprocess.Popen(['java','-Xms64m','-Xmx512m','-XX:ActiveProcessorCount=2',
                        '-Dfeat096.extra.owner='+identifier,*relay_launch,'--spring.profiles.active=eventbus',
                        '--spring.config.additional-location=file:'+str(s.ROOT/'config/relay.yml'),
                        '--server.port=18295'],env=env,cwd=s.ROOT,stdin=subprocess.DEVNULL,
                        stdout=log,stderr=subprocess.STDOUT)
                env.clear()
                guard=subprocess.Popen([sys.executable,'-c',
                    'import os,sys,select,signal;fd=os.pidfd_open(int(sys.argv[1]));select.select([sys.stdin],[],[],240);signal.pidfd_send_signal(fd,signal.SIGKILL)',
                    str(proc.pid)],stdin=subprocess.PIPE,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
                require(wait_for(lambda:proc.poll() is None and 'Started ' in logpath.read_text(errors='replace'),bool,90),
                    'Second actual Relay must start')
                checkpoint=s.broker('checkpoint');before=v.rdc_observations()
                sent=inject(c,target,parent,child,'EXEC',{'correlationId':correlation,
                    'deadlineMillisEpoch':str(int(time.time()*1000)+180000)})
                def read():
                    scan=s.broker('scan',checkpoint=checkpoint)
                    require(scan.get('complete') is True,'Complete second Relay interval required')
                    return scan['events']
                events=wait_for(read,lambda es:any(e.get('correlationId')==correlation
                    and (e['topic'].endswith('_deliver') or e.get('allowed') is False) for e in es),165)
                c.evidence.update(secondRelayPid=proc.pid,originalRelayPid=original,secondRelayEvents=events)
                consumed=sent in logpath.read_text(errors='replace')
                c.evidence['secondRelayConsumedOriginalExec']=consumed
                require(consumed,'Second Relay must receive original EXEC after Broker heartbeat eviction/rebalance')
                state=Path(f'/proc/{original}/stat').read_text().rsplit(')',1)[1].split()[0]
                c.check('originalRelayStillPaused',state in {'T','t'})
                c.check('sharedApprovalUsedBySecondRelay',any(e.get('correlationId')==correlation
                    and e['topic'].endswith('_deliver') for e in events))
                calls=v.rdc_delta(before,v.rdc_observations());c.evidence['secondRelayRdcCalls']=calls
                c.check('noPermissionRecheck',not any(e['path'].endswith('/invocations:check') for e in calls['relay']))
                proc.terminate();proc.wait(timeout=20)
        finally:
            env.clear()
            if proc and proc.poll() is None:proc.kill();proc.wait(timeout=5)
            if guard:guard.stdin.close();guard.wait(timeout=5)
        c.finish()
