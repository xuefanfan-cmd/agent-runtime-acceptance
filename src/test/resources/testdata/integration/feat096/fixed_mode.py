"""Attempt DIRECT against children of an actual persisted multi-target batch."""
from case_runtime import Case, require, wait_for, unique_requests, no_invoke
from owned_restart import restart
from protocol_cases import inject

def run(s,v,name,output):
    with Case(s,v,name,output) as c:
        driver=s.lifecycle_driver
        transitions=c.evidence.setdefault('transitions',[])
        c.restorers.append(lambda:restart(driver,s.ROOT,'mainplan',driver.owned('mainplan'),transitions,
            submit_gate=False,repair_interval=5))
        restart(driver,s.ROOT,'mainplan',driver.owned('mainplan'),transitions,submit_gate=True,repair_interval=300)
        c.baseline()
        def gate(action):
            status,value=v.request('http://127.0.0.1:18191/demo/submit-gate',
                {'id':c.id,'action':action,'phase':'EXEC','targets':c.targets})
            require(status==200,'Original multi-target pre-SDK gate required')
            return value
        gate('arm')
        submitted=c.submit(timeout=240000)
        hit=wait_for(lambda:gate('observe'),lambda x:len(x.get('hits',[]))==3,35)
        c.evidence['originalMultiTargetBatch']=hit
        require(len(hit.get('hits',[]))==3 and all(x['delegateInvoked'] is False for x in hit['hits']),
            'Actual original N=3 AUTH/EXEC snapshot must precede DIRECT attack')
        query=c.query(submitted)
        require(len(query.get('childResults',[]))==3,'Original persistent batch snapshot required')
        checkpoint=s.broker('checkpoint');before=v.execution_counts()
        selected=hit['hits'][:2] if name=='wireDirectMany' else hit['hits'][:1]
        injected=[inject(c,x['targetAgentId'],x['parentInvocationId'],x['childInvocationId'],'DIRECT') for x in selected]
        def read():
            scan=s.broker('scan',checkpoint=checkpoint)
            require(scan.get('complete') is True,'Complete fixed-mode attack interval required')
            return scan['events']
        events=wait_for(read,lambda es:len([e for e in es if e.get('correlationId') in injected
            and (e.get('allowed') is False or e['topic'].endswith('_deliver'))])>=len(injected),25)
        c.evidence['attackEvents']=events
        c.check('fixedOriginalModeRejectsDirect',all(any(e.get('correlationId')==identifier and e.get('allowed') is False
            for e in events)
            for identifier in injected))
        c.check('noDirectBusinessDelivery',not any(e['topic'].endswith('_deliver') for e in events))
        c.check('noBusinessBeforeOriginalExec',no_invoke(before,v.execution_counts()))
        gate('release')
        c.evidence['originalDrained']=c.await_finished(submitted,260)
        c.finish()
