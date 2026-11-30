"""Real RDC 400 validation error propagates through original batch AUTH."""
import json
from case_runtime import Case,require,no_invoke,unique_requests

def run(s,v,name,output):
    with Case(s,v,name,output) as c:
        c.baseline()
        url='http://127.0.0.1:18097/_demo/invalid-authorization-input'
        def control(action):
            status,result=v.request(url,{'id':c.id,'action':action})
            require(status==200,'Owned outbound validation fault control required')
        c.restorers.append(lambda:control('restore'))
        control('arm')
        submitted=c.submit()
        observed=c.await_finished(submitted,65)
        query=c.query(submitted);events=c.scan();calls=c.calls()
        witnesses=[e for e in calls['relay'] if e.get('inputFaultId')==c.id]
        c.evidence['realRdcValidationResponses']=witnesses
        require(witnesses and all(e.get('httpStatus')==400 and e.get('code') in {'VALIDATION_FAILED','INVALID_ARGUMENT'}
            and e.get('actualUpstreamTargetsEmpty') is True for e in witnesses),'Real RDC validation rejection required')
        c.check('specificErrorPreserved','VALIDATION_FAILED' in json.dumps(query)
            or (observed.get('failure') or {}).get('code')=='VALIDATION_FAILED')
        c.check('zeroExecOrDirect',not unique_requests(events,'EXEC') and not unique_requests(events,'DIRECT'))
        c.check('zeroDelivery',not any(e['topic'].endswith('_deliver') for e in events))
        c.check('zeroBusiness',no_invoke(c.before,v.execution_counts()))
        c.check('failedOutcomeVisible',observed.get('finished') is True and bool(observed.get('failure')))
        c.finish()
