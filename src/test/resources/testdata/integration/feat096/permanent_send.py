"""Real Broker NO_PERMISSION rejection, witnessed on the unmodified wire."""
import subprocess,time,json,sys,re,socket
from case_runtime import Case, require, wait_for, children, unique_requests
from owned_restart import restart
from rocketmq_barrier import Barrier,encode,decode,send_frame,read_frame


def run(s,v,name,output):
    with Case(s,v,name,output) as c:
        driver=s.lifecycle_driver
        transitions=c.evidence.setdefault('transitions',[])
        target=c.targets[1]
        barrier=Barrier('EXEC',target,'OBSERVE');barrier.start()
        c.restorers.append(barrier.close)
        c.restorers.append(lambda:restart(driver,s.ROOT,'mainplan',driver.owned('mainplan'),transitions,
            nameserver='127.0.0.1:19876',submit_gate=False,repair_interval=5))
        restart(driver,s.ROOT,'mainplan',driver.owned('mainplan'),transitions,
                nameserver='127.0.0.1:21976',submit_gate=True,repair_interval=5)
        c.baseline()
        def gate(action):
            status,value=v.request('http://127.0.0.1:18191/demo/submit-gate',
                {'id':c.id,'action':action,'phase':'EXEC','targets':[target]})
            require(status==200,'Real pre-SDK gate required')
            return value
        gate('arm')
        submitted=c.submit(timeout=240000)
        hit=wait_for(lambda:gate('observe'),lambda x:bool(x.get('hits')),30)
        c.evidence['preSubmitWitness']=hit
        require(hit.get('hits') and all(r['delegateInvoked'] is False for r in hit['hits']),
                'Original EXEC must be held before Broker limit change')
        base=['docker','compose','-f',str(s.ROOT/'bus/compose.yml'),'exec','-T','broker','sh','mqadmin']
        def command(args):
            result=subprocess.run(base+args,capture_output=True,text=True,timeout=25)
            require(result.returncode==0,'Owned Broker admin operation failed')
            return result.stdout
        def config():return command(['getBrokerConfig','-n','127.0.0.1:19876','-b','127.0.0.1:20911'])
        match=re.search(r'brokerPermission\s*=\s*(\d+)',config())
        require(match is not None,'Actual original Broker write permission required')
        original=int(match.group(1));require(original==6,'Original usable message limit required')
        def limit(value):
            # Use the same real UPDATE_BROKER_CONFIG operation without starting
            # another admin JVM between restriction and the original send.
            with socket.create_connection(('127.0.0.1',20911),timeout=5) as stream:
                send_frame(stream,encode({'code':25,'language':'JAVA','version':373,
                    'opaque':9631,'flag':0,'extFields':{}},
                    ('brokerPermission='+str(value)+'\n').encode()))
                header,_=decode(read_frame(stream))
                require(header.get('code')==0,'Actual Broker config update rejected')
        def order(value):
            command(['updateTopic','-n','127.0.0.1:19876','-b','127.0.0.1:20911',
                '-t','ascend_bus_a2a_req','-p','6','-r','8','-w','8','-o',str(value).lower()])
        topic_command=base+['updateTopic','-n','127.0.0.1:19876','-b','127.0.0.1:20911',
            '-t','ascend_bus_a2a_req','-p','6','-r','8','-w','8','-o','false']
        c.restorers.append(lambda:order(False))
        c.restorers.append(lambda:limit(original))
        restore=base+['updateBrokerConfig','-n','127.0.0.1:19876','-b','127.0.0.1:20911',
            '-k','brokerPermission','-v',str(original)]
        guard=subprocess.Popen([sys.executable,'-c',
            'import select,subprocess,sys,json;select.select([sys.stdin],[],[],180);[subprocess.run(cmd,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL,timeout=25) for cmd in json.loads(sys.argv[1])]',
            json.dumps([restore,topic_command])],stdin=subprocess.PIPE)
        c.restorers.append(lambda:(guard.stdin.close(),guard.wait(timeout=30)))
        order(True)
        limit(4)
        try:
            c.evidence['brokerLimit']={'original':original,'restricted':4}
            gate('release')
            snapshot=wait_for(barrier.snapshot,lambda x:any(e.get('brokerResponseCode')==16 for e in x['events']),25)
            c.evidence['brokerRejectionWitness']=snapshot
            require(any(e.get('parentInvocationId')==submitted['parentInvocationId']
                and e.get('brokerResponseCode')==16 for e in snapshot['events']),
                'Original EXEC requires real Broker NO_PERMISSION response code 16')
            during=c.await_query(submitted,lambda q:children(q).get(target,{}).get('dispatchState') in {'FAILED','RETRYABLE'},10)
            c.evidence['queryDuringRestriction']=during
            c.check('permanentFailureReported',children(during).get(target,{}).get('dispatchState')=='FAILED')
            c.check('rejectedTargetNeverReachedBroker',not any(e.get('targetServiceId')==target
                and e.get('phase')=='EXEC' for e in unique_requests(c.scan())))
        finally:
            limit(original)
            order(False)
        query=c.await_query(submitted,lambda q:False,15)
        final=barrier.snapshot();c.evidence['postRestoreSendWitness']=final
        c.check('permanentNotReplayed',not any(e.get('parentInvocationId')==submitted['parentInvocationId'] and e.get('brokerResponseCode')==0
            for e in final['events']))
        c.check('permanentFailureRetained',children(query).get(target,{}).get('dispatchState')=='FAILED')
        c.finish()
