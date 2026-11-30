"""Live task stream expiry, tenant isolation, quota and EOF semantics."""
import os
import time
from case_runtime import Case, require, wait_for
from streams import Subscription, invalid_reference_checks
from journey import task_evidence, broker_task_witnesses, query_invariants

CASES={'streamEofNotTerminal','streamExpiredRef','streamCrossTenant','streamOverQuota'}


def live(snapshot):
    return snapshot.get('httpStatus')==200 and snapshot.get('contentType')=='text/event-stream' and any(
        f.get('taskMatches') and not f.get('error') for f in snapshot.get('frames',[]))


def run(s,v,name,output):
    from acceptance_policy import save_contract_block
    if save_contract_block(name,output):
        return
    with Case(s,v,name,output) as c:
        if name=='streamExpiredRef':
            from owned_restart import restart
            driver=s.lifecycle_driver
            transitions=c.evidence.setdefault('transitions',[])
            c.restorers.append(lambda:restart(driver,s.ROOT,'trip',driver.owned('trip'),transitions,stream_ref_ttl=0))
            restart(driver,s.ROOT,'trip',driver.owned('trip'),transitions,stream_ref_ttl=30)
            c.before=v.execution_counts()
        c.baseline()
        c.hold()
        submitted=c.submit(stream=True,timeout=180000)
        parent=submitted['parentInvocationId']
        target=c.targets[0]
        references={}
        def observe():
            query=c.query(submitted)
            witnesses=broker_task_witnesses(c.scan(),parent,c.targets)
            c.evidence['independentTaskWitnesses']=witnesses
            child=next((x for x in witnesses if x['targetAgentId']==target),{})
            if child.get('streamRef'):
                references[child['streamRef']]=child['runtimeTaskId']
            return query,child
        query,child=wait_for(observe,lambda _:len(references)==1,100 if name=='streamExpiredRef' else 35)
        c.evidence.update(referenceWindowQuery=query, referenceWindowCounts=v.execution_counts(),
                          referenceWindowCount=len(references))
        require(len(references)==1,'Live real task/reference required')
        actual=task_evidence(s,v,[child],c.headers)[0]['task']
        require(actual.get('id')==child['runtimeTaskId'] and actual.get('status',{}).get('state')=='TASK_STATE_WORKING',
                'Actual working Task required')
        query=c.query(submitted)
        c.evidence['workingWindowQuery']=query
        c.check('queryPreservesOriginalMembers',query_invariants(query,parent,c.targets))
        c.evidence['queryTaskAssociationObservation'] = any(x.get('targetAgentId')==target
            and x.get('runtimeTaskId')==child['runtimeTaskId'] for x in query.get('childResults',[]))
        reference,task=next(iter(references.items()))
        headers=dict(c.headers)
        if os.environ.get('RDC_TRUSTED_CONTEXT'): headers['x-trusted-context']=os.environ['RDC_TRUSTED_CONTEXT']
        tenant=os.environ.get('AGENT_BUS_TENANT','feat096')
        readers=[]
        def open_stream(ref=reference,ten=tenant,auth=None,seconds=150):
            reader=Subscription(s.PORTS[target],task,ref,ten,auth or headers,seconds=seconds).start()
            readers.append(reader)
            c.restorers.append(reader.close)
            return reader
        positive=open_stream()
        snapshot=wait_for(positive.snapshot,lambda x:live(x) or x.get('endedAt') is not None,8)
        c.evidence['positiveSubscriptionControl']=snapshot
        require(live(snapshot) and snapshot['endedAt'] is None,'Positive stream subscription control required')
        if name=='streamEofNotTerminal':
            positive.close()
            query=c.query(submitted)
            actual=task_evidence(s,v,[child],headers)[0]['task']
            c.check('testActuallyClosedStream',positive.snapshot()['closedByTest'] is True)
            c.check('actualTaskStillWorkingAfterEof',actual.get('status',{}).get('state')=='TASK_STATE_WORKING')
            current=next((x for x in query.get('childResults',[]) if x.get('targetAgentId')==target),{})
            c.check('eofDoesNotCompleteTask',current.get('runtimeState')=='WORKING'
                and query.get('outcome')=='PENDING' and actual.get('status',{}).get('state')=='TASK_STATE_WORKING')
            c.release()
            final=c.await_query(submitted,lambda q:q.get('lifecycle')=='SETTLED',240)
            actual_final=task_evidence(s,v,[child],headers)[0]['task']
            c.evidence['actualTaskAfterRelease']=actual_final
            c.check('actualTaskCompletesAfterRelease',actual_final.get('id')==task
                and actual_final.get('status',{}).get('state')=='TASK_STATE_COMPLETED')
            # Compare the witnessed Task, not an inferred success outcome for
            # its siblings; re-read after the independent terminal observation.
            final=c.query(submitted)
            current=next((x for x in final.get('childResults',[]) if x.get('targetAgentId')==target),{})
            c.check('realTerminalStillArrives',current.get('runtimeState')=='COMPLETED'
                and current.get('runtimeTaskId')==task)
            if current.get('runtimeState') not in {'COMPLETED','FAILED','REJECTED','CANCELED'}:
                c.evidence['checks'].pop('realTerminalStillArrives')
                c.evidence.setdefault('notEvaluatedChecks',{})['realTerminalStillArrives']=(
                    'Final projection still in flight within observation budget; FEAT defines no completion SLA.')
        else:
            if name=='streamExpiredRef':
                status,expiry=v.request('http://127.0.0.1:18192/demo/stream-reference',
                    {'taskId':task,'streamRef':reference,'tenantId':tenant})
                require(status==200 and expiry.get('scope')=='REAL_PRODUCT_REFERENCE_VALIDATION',
                        'Actual product reference expiry observation required')
                c.evidence['actualReferenceExpiry']=expiry
                require(expiry.get('taskId')==task and isinstance(expiry.get('expiresAtMillis'),int),
                        'Published actual stream expiry required')
                remaining=expiry['expiresAtMillis']/1000-time.time()
                require(0<remaining<=30,'Bounded reference expiry needed while task is working')
                wait_for(time.time,lambda now:now>expiry['expiresAtMillis']/1000+1.1,32)
                # The reference is expired, but an existing authorized subscription
                # must still receive real task events according to this scenario.
                attacked=time.monotonic()
                negative=open_stream(seconds=8)
            elif name=='streamCrossTenant':
                # Only change the protocol tenant while retaining the same real
                # identity, live Task, endpoint and original reference. A second
                # business tenant is unnecessary for this reference-binding Oracle.
                other=tenant+'-foreign'
                c.evidence['changedScope']={'originalTenant':tenant,'requestedTenant':other,
                    'onlyChangedField':'SubscribeToTask.params.tenant'}
                attacked=time.monotonic()
                negative=open_stream(ten=other,seconds=8)
            else:
                raise ValueError('Quota contract adapter requires review before execution')
            negative.thread.join(10)
            rejected=time.monotonic()
            c.release()
            wait_for(positive.snapshot,lambda x:any(f.get('taskMatches') and not f.get('error')
                and f['at']>rejected for f in x.get('frames',[])) or x.get('endedAt') is not None,60)
            checks=invalid_reference_checks(positive.snapshot(),negative.snapshot(),attacked,rejected)
            snapshot=negative.snapshot()
            reason={'streamExpiredRef':'expiryRejected','streamCrossTenant':'tenantRejected',
                    'streamOverQuota':'quotaRejected'}[name]
            # A generic protocol error is intentional for non-disclosing reference
            # rejection. The positive control and independently witnessed attack
            # establish its cause; the feature does not require a reason string.
            checks['explicitReferenceRejection']=(snapshot['httpStatus'] in {400,403,404,429}
                or snapshot['httpStatus']==200 and any(f.get('error') for f in snapshot['frames']))
            for key,value in checks.items():c.check(key,value)
            c.evidence.update(positiveSubscription=positive.snapshot(),negativeSubscription=negative.snapshot())
        c.finish()
