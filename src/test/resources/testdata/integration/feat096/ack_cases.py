"""Save-before-ACK with original business responses and real Broker offsets."""
import time
from case_runtime import Case, require, wait_for, children
from storage_cases import offset_before_record
from redis_controls import Redis
from owned_restart import restart


def run_callee(s,v,name,output):
    # Admission/projection is saved before deliver ACK, not after Task completion.
    # Arm the store fault before the original delivery can be consumed.
    from journey import broker_task_witnesses,task_evidence
    with Case(s,v,name,output) as c:
        c.baseline()
        target=c.targets[1]
        group='runtime-'+target
        topic='ascend_bus_a2a_deliver'
        with Redis(c.binding.local).reject_writes('callee') as fault:
            c.evidence['realStoreFault']=fault
            submitted=c.submit(timeout=240000)
            parent=submitted['parentInvocationId']
            events=wait_for(c.scan,lambda es:any(e['topic']==topic and
                e.get('parentInvocationId')==parent and e.get('targetServiceId')==target for e in es),35)
            records=[dict(e,group=group) for e in events if e['topic']==topic and
                     e.get('parentInvocationId')==parent and e.get('targetServiceId')==target]
            require(records,'Original actual callee delivery required')
            samples=[]
            deadline=time.monotonic()+5
            while time.monotonic()<deadline:
                samples.append(c.binding.call('consumerOffsets',group=group,topic=topic))
                time.sleep(.25)
            c.evidence.update(unpersistedRecords=records,offsetsWhileWritesDenied=samples)
            c.check('unsavedRecordNeverAcked',all(offset_before_record(x['queues'],r)
                for x in samples for r in records))
            after=v.execution_counts()
            c.evidence['executionDuringFault']=after
            c.check('noBusinessBeforeDurableAdmission',after[target]['processId']==c.before[target]['processId']
                    and after[target]['invoked']==c.before[target]['invoked'])
        restart(s.lifecycle_driver,s.ROOT,'hotel',s.lifecycle_driver.owned('hotel'),
                c.evidence.setdefault('transitions',[]))
        query=c.await_query(submitted,lambda q:q.get('lifecycle')=='SETTLED',240)
        witnesses=broker_task_witnesses(c.scan(),parent,c.targets)
        c.evidence['independentTaskWitnesses']=witnesses
        actual=task_evidence(s,v,witnesses,c.headers)
        c.evidence['actualRecoveredTasks']=actual
        c.check('actualOriginalTasksRecover',len(actual)==3 and all(t['task'].get('id')==t['requestedTaskId']
            and t['task'].get('status',{}).get('state')=='TASK_STATE_COMPLETED' for t in actual))
        c.stable_query(query,parent)
        c.check('originalResultEventuallyQueryable',query.get('outcome')=='ALL_SUCCEEDED' and all(any(
            q.get('targetAgentId')==w['targetAgentId'] and q.get('childInvocationId')==w['childInvocationId']
            and q.get('runtimeTaskId')==w['runtimeTaskId'] for q in query.get('childResults',[])) for w in witnesses))
        c.finish()


def run(s,v,name,output):
    callee=name=='ackCalleeSaveFailure'
    with Case(s,v,name,output) as c:
        c.baseline()
        c.hold()
        submitted=c.submit(timeout=180000)
        parent=submitted['parentInvocationId']
        target=c.targets[1]
        original,witnesses=c.working_witnesses(submitted)
        witness={row['targetAgentId']:row for row in witnesses}[target]
        task=witness['runtimeTaskId']
        child_id=witness['childInvocationId']
        requests=[e for e in c.scan() if e['topic'].endswith('_req') and e.get('phase')=='EXEC'
                  and e.get('childInvocationId')==child_id]
        correlations={e.get('correlationId') for e in requests}
        require(len(correlations)==1 and None not in correlations,'Original EXEC correlation required')
        group='runtime-'+target if callee else 'runtime-caller-travel-mainplan'
        topic='ascend_bus_a2a_deliver' if callee else 'ascend_bus_a2a_resp_out'
        before_offsets=c.binding.call('consumerOffsets',group=group,topic=topic)
        c.evidence['offsetsBeforeFault']=before_offsets
        if callee:
            delivered=[e for e in c.scan() if e['topic']==topic and e.get('correlationId') in correlations
                       and e.get('targetServiceId')==target]
            for record in delivered:record['group']=group
            require(delivered and all(offset_before_record(before_offsets['queues'],r) for r in delivered),
                    'Original in-flight nonstreaming deliver must not be ACKed before projection fault')
        with Redis(c.binding.local).reject_writes('callee' if callee else 'caller') as fault:
            c.evidence['realStoreFault']=fault
            fault_checkpoint=s.broker('checkpoint')
            c.release()
            # GetTask is the public Runtime state; a demo future is never used
            # to assert that a projection was durably saved.
            from journey import task_evidence
            actual=wait_for(lambda:task_evidence(s,v,[witness],c.headers),
                lambda rows:rows[0]['task'].get('status',{}).get('state')=='TASK_STATE_COMPLETED',140)
            require(actual[0]['task'].get('status',{}).get('state')=='TASK_STATE_COMPLETED',
                    'Original real business must finish while projection writes are denied')
            c.evidence['actualTaskDuringStoreFault']=actual
            def fault_events():
                # Non-streaming delivery remains in-flight during real business;
                # callee markAdmitted/projection follows completion, before ACK.
                # Caller response must instead be a NEW post-fault response.
                scan=s.broker('scan',checkpoint=c.checkpoint if callee else fault_checkpoint)
                require(scan.get('complete') is True,'Complete fault response interval required')
                c.evidence['faultIntervalEvents']=scan['events']
                return scan['events']
            events=wait_for(fault_events,lambda es:any(e['topic']==topic and
                e.get('correlationId') in correlations and (not callee or e.get('targetServiceId')==target)
                for e in es),20)
            records=[e for e in events if e['topic']==topic and e.get('correlationId') in correlations
                and (not callee or e.get('targetServiceId')==target)
                and (callee or e.get('taskId')==task)]
            require(records,'Original Broker record must be independently located')
            for record in records:record['group']=group
            # Observe the commit interval, not only one potentially early sample.
            samples=[]
            deadline=time.monotonic()+5
            while time.monotonic()<deadline:
                samples.append(c.binding.call('consumerOffsets',group=group,topic=topic))
                time.sleep(.25)
            c.evidence['offsetsWhileWritesDenied']=samples
            c.evidence['unpersistedRecords']=records
            c.check('unsavedRecordNeverAcked',all(offset_before_record(x['queues'],r)
                    for x in samples for r in records))
        role='hotel' if callee else 'mainplan'
        restart(s.lifecycle_driver,s.ROOT,role,s.lifecycle_driver.owned(role),
                c.evidence.setdefault('transitions',[]))
        query=c.await_query(submitted,lambda q:q.get('lifecycle')=='SETTLED',140)
        c.stable_query(query,parent)
        c.check('originalAssociationRecovers',set(children(query))==set(children(original)) and all(
            children(query)[t].get('childInvocationId')==children(original)[t]['childInvocationId']
            for t in children(original)))
        c.check('originalResultEventuallyQueryable',query.get('outcome')=='ALL_SUCCEEDED'
                and children(query).get(target,{}).get('runtimeTaskId')==task)
        c.finish()
