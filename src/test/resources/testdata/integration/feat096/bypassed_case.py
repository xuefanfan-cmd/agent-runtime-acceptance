"""Actual RDC BYPASSED response using its documented authorization switch."""
from case_runtime import Case, require, unique_requests, no_invoke
import json,os
from owned_restart import restart


def run(s,v,name,output):
    with Case(s,v,name,output) as c:
        c.baseline()
        driver=s.lifecycle_driver
        transitions=c.evidence.setdefault('transitions',[])
        c.restorers.append(lambda:restart(driver,s.ROOT,'rdc',driver.owned('rdc'),transitions,rdc_auth_enabled=True))
        restart(driver,s.ROOT,'rdc',driver.owned('rdc'),transitions,rdc_auth_enabled=False)
        restart(driver,s.ROOT,'rdc-relay-observer',driver.owned('rdc-relay-observer'),transitions)
        c.rpc_before=v.rdc_observations()
        status,control=v.request('http://127.0.0.1:18096/v2/authorization/invocations:check',
            {'requestId':c.id+'-bypass-control','callerAgentId':'travel-mainplan','targetAgentIds':c.targets,
             'conversationId':c.id,'operation':'SendMessage'},
            {**c.headers,'X-Tenant-ID':os.environ.get('AGENT_BUS_TENANT','feat096')})
        c.evidence['realRdcBypassedPositiveControl']=control
        require(status==200 and 'BYPASSED' in json.dumps(control),'Disabled real RDC must report BYPASSED')
        submitted=c.submit()
        result=c.await_finished(submitted,70)
        query=c.query(submitted)
        events,calls=c.scan(),c.calls()
        permissions=[e for e in calls['relay'] if e['path'].endswith('/invocations:check')]
        bypassed=[e for e in permissions if e.get('code')=='BYPASSED' or
            any(r.get('code')=='BYPASSED' for r in e.get('results',[])) or
            'BYPASSED' in json.dumps(e.get('results',[]))]
        c.evidence['actualBypassedDecisions']=bypassed
        require(bypassed,'Original real RDC must return BYPASSED')
        c.check('noExecForBypassedDecision',not unique_requests(events,'EXEC'))
        c.check('noDeliveryForBypassedDecision',not any(e['topic'].endswith('_deliver') for e in events))
        c.check('noBusinessForBypassedDecision',no_invoke(c.before,v.execution_counts()))
        c.check('explicitFailClosed',result.get('finished') is True and bool(result.get('failure')))
        c.check('notSuccessful',query.get('outcome') not in {'ALL_SUCCEEDED','PARTIAL_FAILURE'})
        c.finish()

