"""Real pre-SDK crash window: demo SPI decorator holds the original envelope.

No store mutation, fabricated receipt, or synthetic verdict. Repair scan interval
is lengthened before admission so its first startup scan precedes the test batch;
the normal interval is restored on crash recovery. All original send paths remain.
"""
import time
from case_runtime import Case, require, wait_for, children, unique_requests
from full_stack import process_environment
from owned_restart import restart
from journey import broker_task_witnesses, task_evidence


def run(s,v,name,output):
    expired=name in {'recoveryExpiredUnsent','recoveryExpiredDenied'}
    denied=name=='recoveryExpiredDenied'
    phase='EXEC' if expired or name=='recoveryApprovedUnsent' else 'DIRECT'
    with Case(s,v,name,output) as c:
        driver=s.lifecycle_driver
        env=process_environment(driver.owned('mainplan'))
        original_interval=env.get('OPENJIUWEN_SERVICE_BUS_CONSUMER_TUNING_REPAIRINTERVAL','5s')
        original_gate=env.get('DEMO_SUBMIT_GATE_ENABLED','false')
        env.clear()
        require(original_interval=='5s' and original_gate=='false','Unmodified caller gate/repair baseline required')
        transitions=c.evidence.setdefault('transitions',[])
        c.restorers.append(lambda:restart(driver,s.ROOT,'mainplan',driver.owned('mainplan'),transitions,
            submit_gate=False,repair_interval=5))
        restart(driver,s.ROOT,'mainplan',driver.owned('mainplan'),transitions,submit_gate=True,repair_interval=300)
        actual_env=process_environment(driver.owned('mainplan'))
        c.evidence['deployedGateConfiguration']={
            'enabled':actual_env.get('DEMO_SUBMIT_GATE_ENABLED')=='true',
            'repairInterval':actual_env.get('OPENJIUWEN_SERVICE_BUS_CONSUMER_TUNING_REPAIRINTERVAL')}
        actual_env.clear()
        require(c.evidence['deployedGateConfiguration']=={'enabled':True,'repairInterval':'300s'},
                'Original pre-SDK fault configuration not deployed')
        if expired:
            env=process_environment(driver.owned('relay'))
            ttl=int(env.get('DEMO_APPROVAL_TTL_SECONDS','1800'));env.clear()
            c.restorers.append(lambda:restart(driver,s.ROOT,'relay',driver.owned('relay'),transitions,approval_ttl=ttl))
            restart(driver,s.ROOT,'relay',driver.owned('relay'),transitions,approval_ttl=10)
        c.baseline()
        targets=c.targets if phase=='EXEC' else c.targets[:1]
        def gate(action):
            status,value=v.request('http://127.0.0.1:18191/demo/submit-gate',{
                'id':c.id,'action':action,'phase':phase,'targets':targets})
            require(status==200,'Owned pre-SDK gate unavailable')
            return value
        armed=gate('arm')
        c.evidence['gateArm']=armed
        submitted=c.submit(targets=targets,timeout=240000)
        parent=submitted['parentInvocationId']
        witness=wait_for(lambda:gate('observe'),lambda w:
            {r['targetAgentId'] for r in w.get('hits',[]) if r['parentInvocationId']==parent}==set(targets),35)
        hits=witness.get('hits',[])
        c.evidence['preSubmitWitness']=witness
        require(len(hits)==len(targets) and {r['targetAgentId'] for r in hits}==set(targets)
            and all(r['parentInvocationId']==parent and r['childInvocationId'] and r['delegateInvoked'] is False
                    and r['phase']==phase for r in hits),'Exactly one blocked original intent per target required')
        original=c.query(submitted)
        c.evidence['originalPreCrashQuery']=original
        require(set(children(original))==set(targets) and all(
            children(original)[r['targetAgentId']].get('childInvocationId')==r['childInvocationId'] for r in hits),
            'Durable original query must corroborate held intent identities')
        before=c.scan()
        require(not any(e.get('phase')==phase and e.get('parentInvocationId')==parent
                for e in before),'No business request may reach Broker before crash')
        counts=v.execution_counts()
        require(all(counts[t]['invoked']==c.before[t]['invoked'] for t in targets),'No pre-crash business invocation')
        if expired:
            verdicts=[e for e in before if e.get('eventType')=='A2A_AUTH_VERDICT' and e.get('allowed') is True
                      and e.get('correlationId') in {r['correlationId'] for r in hits}]
            require({e['correlationId'] for e in verdicts}=={r['correlationId'] for r in hits},'Original real allows required')
            deadline=max(e['storeTimestamp'] for e in verdicts)/1000+10
            require(deadline-time.time()<30,'Bounded actual approval expiry required')
            wait_for(time.time,lambda now:now>deadline+.2,31)
            c.evidence['originalApprovalExpiredAt']=deadline
        if denied:
            c.binding.call('permissionDeny.arm',runId=c.id,target=targets[1],role='relay')
            c.restorers.append(lambda:c.binding.call('permissionDeny.restore',runId=c.id,target=targets[1],role='relay'))
            changed=c.binding.call('permissionDeny.observe',runId=c.id,target=targets[1],role='relay')
            require(changed.get('permission')=='DENY','Real post-approval permission revocation required')
            c.evidence['permissionRevocation']=changed
        pre=gate('observe')
        require(len(pre['hits'])==len(hits),'Background submit changed unsent window')
        checkpoint=s.broker('checkpoint')
        before_rpc=v.rdc_observations()
        old=driver.owned('mainplan')
        new=restart(driver,s.ROOT,'mainplan',old,transitions,submit_gate=False,repair_interval=5,crash=True)
        c.check('originalCallerActuallyCrashed',old!=new and not driver.alive(old))
        query=c.await_query(submitted,lambda q:q.get('lifecycle')=='SETTLED',240)
        scan=s.broker('scan',checkpoint=checkpoint)
        require(scan.get('complete') is True,'Complete post-crash Broker interval required')
        events=scan['events'];c.evidence['postCrashEvents']=events
        requests=unique_requests(events)
        c.stable_query(query,parent,targets)
        c.check('originalChildrenSurvive',set(children(query))==set(targets) and all(
            children(query)[r['targetAgentId']].get('childInvocationId')==r['childInvocationId'] for r in hits))
        if expired:
            # Feature A23 permits re-AUTH; it never permits expired approval to
            # authorize delivery. Record both recovery strategy and fail-closed.
            auth=[e for e in requests if e.get('phase')=='AUTH']
            c.evidence['fullReauthorizationObserved']={e.get('targetServiceId') for e in auth}==set(targets)
            deliveries=[e for e in events if e['topic'].endswith('_deliver')]
            allowed={e.get('correlationId') for e in events if e.get('eventType')=='A2A_AUTH_VERDICT'
                and e.get('allowed') is True and (not deliveries or
                    e.get('storeTimestamp',float('inf'))<=min(d.get('storeTimestamp',0) for d in deliveries))}
            c.check('expiredApprovalDoesNotBypassRelay',not any(e['topic'].endswith('_deliver') for e in events)
                or c.evidence['fullReauthorizationObserved'] and all(e.get('correlationId') in allowed for e in auth))
            c.evidence.setdefault('notEvaluatedChecks',{})['explicitRecoveryOutcome']=(
                'TBD-06: expired unsent/unknown recovery presentation is not frozen; no exact NO_APPROVAL or parent enum required.')
            if denied:
                c.check('revokedTargetPreventsAllExecution',not any(e['topic'].endswith('_deliver') for e in events))
        else:
            uncertain=any(row.get('dispatchState') in {'SENDING','UNRESOLVED'}
                for row in children(original).values())
            if uncertain and not requests:
                c.evidence.setdefault('notEvaluatedChecks',{})['originalModeSurvives']=(
                    '#781: pre-SDK hold is not proof that durable SENDING is recoverably unsent; freeze this boundary before requiring replay.')
            else:
                c.check('originalModeSurvives',bool(requests) and all(e.get('phase')==phase for e in requests))
            calls=v.rdc_delta(before_rpc,v.rdc_observations());c.evidence['postCrashRdcCalls']=calls
            if phase=='DIRECT' and (requests or not uncertain):
                c.check('recoveryRechecksRealPermission',any(e['path'].endswith('/invocations:check')
                    and e.get('allAllowed') is True for e in calls['relay']))
            elif phase=='EXEC':
                c.check('validApprovalNoReauth',not any(e.get('phase')=='AUTH' for e in requests)
                    and not any(e['path'].endswith('/invocations:check') for e in calls['relay']))
            witnesses=broker_task_witnesses(c.scan(),parent,targets)
            tasks=task_evidence(s,v,witnesses,c.headers);c.evidence['actualRecoveredTasks']=tasks
            if uncertain and not requests:
                c.evidence.setdefault('notEvaluatedChecks',{})['originalWorkActuallyCompletes']=(
                    '#781: unresolved send boundary; absence of replay is not independently a query projection defect.')
            else:
                c.check('originalWorkActuallyCompletes',len(tasks)==len(targets) and all(
                    t['task'].get('id')==t['requestedTaskId'] and t['task'].get('status',{}).get('state')=='TASK_STATE_COMPLETED'
                    for t in tasks))
            if witnesses:
                c.check('recoveredResultQueryable',all(
                    children(query).get(w['targetAgentId'],{}).get('runtimeTaskId')==w['runtimeTaskId'] for w in witnesses))
                if len(tasks)==len(targets) and all(t['task'].get('status',{}).get('state')=='TASK_STATE_COMPLETED' for t in tasks):
                    c.check('completedRecoveredWorkProjected',query.get('outcome')=='ALL_SUCCEEDED')
            else:
                c.evidence.setdefault('notEvaluatedChecks',{})['recoveredResultQueryable']=(
                    'No original real Task/result witnessed; resolve send recovery before evaluating result projection.')
        c.finish()
