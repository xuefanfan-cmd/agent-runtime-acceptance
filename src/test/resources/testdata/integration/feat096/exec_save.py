"""Reject real caller writes after final real AUTH allow, before EXEC admission."""
from case_runtime import Case, require, wait_for, unique_requests, no_invoke
from redis_controls import Redis
from verdicts import actual_allow


def run(s,v,name,output):
    with Case(s,v,name,output) as c:
        c.baseline()
        redis=Redis(c.binding.local)
        target=c.targets[1]
        url='http://127.0.0.1:18097/_demo/target-response-gate'
        def release():
            status,body=v.request(url,{'id':c.id,'target':target,'action':'release'})
            require(status==200 and body.get('configured') is True,'Last AUTH response gate cleanup failed')
        c.restorers.append(release)
        status,body=v.request(url,{'id':c.id,'target':target,'action':'hold'})
        require(status==200 and body.get('configured') is True,'Last AUTH response gate unavailable')
        submitted=c.submit(timeout=120000)
        def held():
            rows=[e for e in c.calls()['relay'] if e.get('responseGateId')==c.id]
            return rows
        rows=wait_for(held,lambda es:any(e.get('responseHeld') is True for e in es),20)
        require(len(rows)==1 and rows[0].get('responseHeld') is True and actual_allow(rows[0],target),
                'Real final AUTH allow must be held before caller save fault')
        c.evidence['heldRealAllow']=rows
        # Do not spend a Broker JVM startup inside Relay's five-second response timeout.
        with redis.reject_writes('caller_exec') as fault:
            c.evidence['writeFault']=fault
            release()
            observed=c.await_finished(submitted,30)
            events=c.scan()
            auth_ids={e.get('correlationId') for e in unique_requests(events,'AUTH')}
            require(len(auth_ids)==3 and all(any(e.get('eventType')=='A2A_AUTH_VERDICT'
                and e.get('correlationId')==cid and e.get('allowed') is True for e in events)
                for cid in auth_ids),'All real allow verdicts must arrive before EXEC persistence failure')
            c.check('explicitPersistenceFailure',observed.get('finished') is True and
                (observed.get('failure') or {}).get('code') in
                {'OUTBOX_WRITE_FAILED','PENDING_WRITE_FAILED','STORE_UNAVAILABLE'})
            c.check('notSuccessfullyAdmitted',observed.get('result') is None)
            c.check('noExecDuringFailedCommit',not unique_requests(c.scan(),'EXEC'))
        # Observe at least one documented retry interval before declaring an
        # unsuccessful commit incapable of launching delayed work.
        import time
        wait_for(time.monotonic,lambda now:False,12)
        events=c.scan()
        c.check('noExecAfterStoreRecovery',not unique_requests(events,'EXEC'))
        c.check('noBusiness',no_invoke(c.before,v.execution_counts()))
        c.finish()
