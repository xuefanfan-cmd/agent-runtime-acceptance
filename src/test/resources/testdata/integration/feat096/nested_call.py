"""Actual inbound trip AgentHandler delegates to two real hotel Runtime targets."""
from case_runtime import Case,require
from journey import phase_shape,broker_task_witnesses,task_evidence
from owned_restart import restart

def run(s,v,name,output):
    with Case(s,v,name,output) as c:
        driver=s.lifecycle_driver
        transitions=c.evidence.setdefault('transitions',[])
        restart(driver,s.ROOT,'trip',driver.owned('trip'),transitions)
        c.before=v.execution_counts()
        c.baseline()
        local=c.binding.local
        previous=local.admin('/agents/travel-trip/callable-agents')
        applied=[{'agentId':t} for t in c.targets[1:]]
        def restore():
            current=local.admin('/agents/travel-trip/callable-agents')
            require(current['entries'] in (applied,previous['entries']),'Nested permissions changed externally')
            local.admin('/agents/travel-trip/callable-agents','PUT',
                {'entries':previous['entries'],'expectedRevision':current['revision']})
        c.restorers.append(restore)
        local.admin('/agents/travel-trip/callable-agents','PUT',{'entries':applied,'expectedRevision':previous['revision']})
        submitted=c.submit(targets=c.targets[:1],timeout=300000,body={'contextId':'nested-'+c.id})
        observed=c.await_finished(submitted,320)
        events=c.scan()
        downstream=[e for e in events if e['topic'].endswith('_req') and e.get('sourceServiceId')=='travel-trip']
        c.evidence['nestedRequests']=downstream
        c.check('nestedOriginalUserToken',len(downstream)==4 and all(e.get('authorizationMatchesExpected') is True
            and e.get('authorizationAbsentFromPayload') is True for e in downstream))
        c.check('nestedAuthExec',phase_shape(downstream,2,c.targets[1:])[0])
        witnesses=broker_task_witnesses(events,'nested-'+c.id+'-children',c.targets[1:])
        tasks=task_evidence(s,v,witnesses,c.headers);c.evidence['nestedActualTasks']=tasks
        c.check('nestedRealBusiness',len(tasks)==2 and all(t['task'].get('status',{}).get('state')=='TASK_STATE_COMPLETED'
            for t in tasks) and observed.get('finished') is True and not observed.get('failure'))
        c.finish()
