"""A real RDC allow must not become a usable approval if Redis rejects saving it."""
from case_runtime import Case, require, wait_for, unique_requests, no_invoke
from protocol_cases import inject
from redis_controls import Redis
from verdicts import actual_allow


def run(s,v,name,output):
    with Case(s,v,name,output) as c:
        c.baseline()
        with Redis(c.binding.local).reject_writes('relay') as fault:
            c.evidence['writeFault']=fault
            submitted=c.submit(timeout=60000)
            outcome=c.await_finished(submitted,75)
            events=c.scan()
            permissions=[e for e in c.calls()['relay'] if e['path'].endswith('/invocations:check')]
            c.check('actualPerTargetAllow',len(permissions)==len(c.targets) and all(
                sum(actual_allow(e,t) for e in permissions)==1 for t in c.targets))
            c.check('noPublishedAllowBeforeSave',not any(e.get('eventType')=='A2A_AUTH_VERDICT'
                and e.get('allowed') is True for e in events))
            c.check('explicitFailure',outcome.get('finished') is True and bool(outcome.get('failure')))
            c.check('noExec',not unique_requests(events,'EXEC'))
            auths=unique_requests(events,'AUTH')
        require(len(auths)==len(c.targets),'Original AUTH associations required for failed-save replay control')
        checkpoint=c.s.broker('checkpoint')
        sent=[]
        for request in auths:
            sent.append(inject(c,request['targetServiceId'],submitted['parentInvocationId'],
                               request['childInvocationId'],'EXEC'))
        def read():
            result=c.s.broker('scan',checkpoint=checkpoint)
            require(result.get('complete') is True,'Complete failed approval observation required')
            return result['events']
        after=wait_for(read,lambda es:all(any(e.get('correlationId')==mid and
            e.get('allowed') is False for e in es) for mid in sent),25)
        c.evidence['afterStoreRecovery']=after
        c.check('failedApprovalNeverUsable',all(any(e.get('correlationId')==mid and
            e.get('allowed') is False and e.get('code')=='NO_APPROVAL' for e in after) for mid in sent))
        c.check('zeroDelivery',not any(e['topic'].endswith('_deliver') for e in [*events,*after]))
        c.check('zeroBusiness',no_invoke(c.before,v.execution_counts()))
        c.finish()
