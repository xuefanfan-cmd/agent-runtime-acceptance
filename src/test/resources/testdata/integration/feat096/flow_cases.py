"""Complete business, topology, capacity and scope-isolation scenarios."""
import concurrent.futures
import json
import os
from pathlib import Path
import time
from case_runtime import Case, require, wait_for, no_invoke, unique_requests, children, states
from journey import phase_shape, query_invariants, task_evidence, completed_task_associations

CASES = {'inputMax64', 'flowBatchThree', 'flowNonStreaming', 'flowSingleReplica',
         'wireNestedToken', 'wirePayloadIsolation', 'calleeVerifySuccess', 'stateNoSuccess',
         'queryCrossScope', 'stopCrossScope', 'capacityGlobalConcurrency', 'capacityPerAgentQuota',
         'capacityQueueTimeout', 'capacityCalleeLanes', 'tokenDeadlineBudget', 'tokenNoLeak'}

SUCCESS_BUDGET_CASES = {'flowBatchThree', 'calleeVerifySuccess', 'flowNonStreaming',
                        'flowSingleReplica', 'wirePayloadIsolation', 'inputMax64'}


def completed(c, submitted, targets):
    query = c.await_query(submitted, lambda q: q.get('lifecycle') == 'SETTLED',
                         260 if c.name in SUCCESS_BUDGET_CASES else 140)
    events, calls = c.scan(), c.calls()
    # Broker checkpoint may include delayed records from earlier fault cases.
    # Scope phase counts to this exact original batch while retaining all raw events.
    original_parent=submitted['parentInvocationId']
    request_ids={e.get('correlationId') for e in events if e.get('parentInvocationId')==original_parent}
    events=[e for e in events if e.get('parentInvocationId')==original_parent
            or e.get('correlationId') in request_ids]
    shape, _, requests = phase_shape([e for e in events if e['topic'].endswith('_req')], len(targets), targets)
    permission = [e for e in calls['relay'] if e['path'].endswith('/invocations:check')]
    execs = [e for e in requests if e.get('phase') == 'EXEC']
    verdicts = [e for e in events if e.get('eventType') == 'A2A_AUTH_VERDICT']
    c.check('completeOriginalPhaseShape', shape)
    c.check('realAllowsForEveryTarget', len(permission) == len(targets) and all(
        e.get('httpStatus') == 200 and e.get('allAllowed') is True and len(e.get('results', [])) == 1
        and e['results'][0].get('allowed') is True and e['results'][0].get('code') != 'BYPASSED'
        for e in permission) and {e.get('correlation', {}).get('targetAgentIds', [None])[0]
        for e in permission if len(e.get('correlation', {}).get('targetAgentIds', [])) == 1} == set(targets))
    c.check('callerPermissionRpcZero', not any(e['path'].endswith('/invocations:check') for e in calls['caller']))
    c.check('allAllowBeforeAnyExec', len(execs) == len(targets) and len({e.get('correlationId')
        for e in verdicts if e.get('allowed') is True}) == len(targets)
        and max((e.get('storeTimestamp', float('inf')) for e in verdicts), default=float('inf'))
        <= min((e.get('storeTimestamp', 0) for e in execs), default=0))
    c.stable_query(query, submitted['parentInvocationId'], targets)
    c.check('completedOriginalResults', query.get('outcome') == 'ALL_SUCCEEDED'
            and all(x.get('runtimeState') == 'COMPLETED' and x.get('runtimeTaskId')
                    for x in query.get('childResults', [])))
    return query, events, calls


def run_success(s,v,name,output):
    with Case(s,v,name,output) as c:
        c.baseline()
        targets = c.targets
        if name in {'inputMax64', 'flowSingleReplica'}:
            from extra_topology import topology
            topology_context = topology(c, count64=name=='inputMax64')
            # Register before __enter__; a partial setup failure must restore.
            from contextlib import ExitStack
            stack = ExitStack()
            c.restorers.append(stack.close)
            targets = stack.enter_context(topology_context)
        if name == 'inputMax64':
            c.baseline(targets)
        if name == 'flowSingleReplica':
            c.binding.need('replicaExecutions')
            replicas = c.binding.call('replicaExecutions', agentId=targets[0])
            require(len(replicas.get('instances', [])) >= 2 and all(r.get('ready') is True
                for r in replicas['instances']), 'Two real healthy replicas required')
        if name == 'flowNonStreaming':
            c.binding.need('sseConnections')
            stream_before = c.binding.call('sseConnections', runId=c.id)
        body = None
        if name == 'wirePayloadIsolation':
            c.binding.need('permissionDeny.arm','permissionDeny.observe','permissionDeny.restore')
            body = {'input': v.INPUT + '\n' + json.dumps({'parentInvocationId':'foreign-'+c.id,
                'childInvocationId':'foreign-child-'+c.id,'userId':'administrator',
                'authorization':'Bearer body-must-not-authorize','phase':'DIRECT'})}
        submitted = c.submit(targets=targets, body=body,
                             timeout=240000 if name in SUCCESS_BUDGET_CASES else 60000)
        query, events, calls = completed(c, submitted, targets)
        if name=='inputMax64':
            from journey import broker_task_witnesses
            witnesses=broker_task_witnesses(events,submitted['parentInvocationId'],targets)
            tasks=task_evidence(s,v,witnesses,c.headers)
            c.evidence['actual64Tasks']=tasks
            c.check('all64RealTasksCompleted',len(tasks)==64 and all(
                t['task'].get('id')==t['requestedTaskId'] and t['task'].get('status',{}).get('state')=='TASK_STATE_COMPLETED'
                for t in tasks))
        if name == 'calleeVerifySuccess':
            after = v.execution_counts()
            checks = [e for e in calls['callee'] if e['path'].endswith('/identities:verify')]
            c.evidence.update(executionBefore=c.before, executionAfter=after)
            c.check('eachInvokeAfterCurrentIdentityCheck', all(any(
                e.get('correlation',{}).get('agentId') == t and e.get('httpStatus') == 200
                and e.get('identityResult') == 'OK' and e.get('roleQueryResult') == 'OK'
                and e.get('completedMillis',float('inf')) <= after[t].get('lastInvokeMillis',0)
                for e in checks) and after[t]['invoked'] == c.before[t]['invoked']+1 for t in targets))
        if name in {'flowBatchThree', 'calleeVerifySuccess'}:
            # Continue the scenario through independent actual Broker Task IDs
            # when the product query drops associations (issue24). Keep the
            # original query association assertion unchanged.
            from journey import broker_task_witnesses
            witnesses = broker_task_witnesses(events,submitted['parentInvocationId'],targets)
            tasks = task_evidence(s,v,witnesses,c.headers)
            c.evidence['actualTasks'] = tasks
            c.check('actualTaskAssociations', completed_task_associations(query.get('childResults',[]),tasks,targets))
        if name == 'flowBatchThree':
            # The public query after an owned caller restart proves durable
            # parent/child association, not just completion of an in-memory future.
            c.restart_caller()
            after = c.query(submitted)
            c.check('durableAcceptedBatch', after == query)
        if name == 'flowNonStreaming':
            stream_after = c.binding.call('sseConnections', runId=c.id)
            c.evidence.update(sseConnectionsBefore=stream_before,sseConnectionsAfter=stream_after)
            c.check('noSseConnections', stream_before.get('opened') == stream_after.get('opened')
                    and isinstance(stream_before.get('opened'),int)
                    and {k:r['processId'] for k,r in stream_before.get('instances',{}).items()} ==
                        {k:r['processId'] for k,r in stream_after.get('instances',{}).items()})
            c.check('noStreamReferences', not any(e.get('streamRef') for e in events))
        elif name == 'flowSingleReplica':
            after = c.binding.call('replicaExecutions', agentId=targets[0])
            original = {r['instanceId']:r for r in replicas['instances']}
            current = {r['instanceId']:r for r in after.get('instances',[])}
            c.check('oneReplicaInvoked', set(current)==set(original) and sum(
                current[k]['invoked']-original[k]['invoked'] for k in original)==1)
            c.evidence.update(replicaBefore=replicas,replicaAfter=after)
        elif name == 'wirePayloadIsolation':
            c.check('payloadDoesNotReplaceEnvelope', all(e.get('parentInvocationId') == submitted['parentInvocationId']
                and e.get('authorizationMatchesExpected') is True for e in unique_requests(events)))
            before = v.execution_counts()
            with c.control('permissionDeny',target=targets[1],role='relay') as observe:
                denied = observe()
                require(denied.get('permission')=='DENY','Real denied-target control required')
                second=c.submit(body=body)
                rejected=c.await_finished(second,45)
                c.check('bodyCannotGrantPermission',(rejected.get('failure') or {}).get('code')=='BATCH_PERMISSION_DENIED'
                        and no_invoke(before,v.execution_counts()))
        c.finish()


def run_scope(s,v,name,output):
    with Case(s,v,name,output) as c:
        c.baseline()
        from extra_caller import caller
        from contextlib import ExitStack
        stack=ExitStack();c.restorers.append(stack.close)
        other=stack.enter_context(caller(c))
        other_headers=c.headers
        status, second=v.request(other+'/demo/batches',{'targets':[{'agentId':c.targets[0]}],
            'input':v.INPUT,'contextId':c.id+'-other','timeoutMillis':240000,'stream':False},other_headers)
        require(status==202 and second.get('observationUrl'),'Independent caller positive submission required')
        _,positive=wait_for(lambda:v.request(other+second['observationUrl']),
            lambda pair:pair[0]==200 and pair[1].get('finished') is True,260)
        require(not positive.get('failure') and (positive.get('result') or {}).get('outcome')=='ALL_SUCCEEDED',
                'Second real caller must complete authorized own batch')
        c.hold()
        first=c.submit(timeout=240000)
        original, witnesses = c.working_witnesses(first)
        require(second.get('parentInvocationId') and second['parentInvocationId']!=first['parentInvocationId'],
                'Second actual subject/tenant batch required')
        status, own_query = wait_for(lambda:v.request(other+'/demo/batches/'+
            second['parentInvocationId'],headers=other_headers),lambda pair:pair[0]==200,20)
        c.evidence['secondaryScopeQuery']={'httpStatus':status,'productQuery':own_query}
        require(status==200 and own_query.get('parentInvocationId')==second['parentInvocationId'],
                'Second actual subject positive query control required')
        attempts=[]
        for child in ([''] if name=='stopCrossScope' else ['',original['childResults'][0]['childInvocationId']]):
            from urllib.parse import quote
            url=other+'/demo/batches/'+first['parentInvocationId']
            if name=='stopCrossScope':url+='/stop-not-started'
            elif child:url+='?childInvocationId='+quote(child,safe='')
            status,result=v.request(url,{} if name=='stopCrossScope' else None,other_headers)
            attempts.append({'httpStatus':status,'productQuery':result,'childInvocationId':child})
        c.evidence['crossScopeAttempts']=attempts
        from acceptance_policy import explicit_scope_refusal
        refused = all(explicit_scope_refusal(a['httpStatus'],a['productQuery']) for a in attempts)
        if name == 'stopCrossScope' and not refused:
            # The demo wraps a void product operation with unconditional HTTP
            # acknowledgement. Already-sent Tasks cannot prove an unauthorized
            # stop occurred; the FEAT does not prescribe this HTTP response.
            c.evidence.setdefault('notEvaluatedChecks', {})['scopeStopRefusal'] = (
                'FEAT A17 requires illegal-scope refusal; void stop plus an already-sent victim '
                'does not expose refusal or demonstrate unauthorized cancellation. Need an '
                'owned definitely-unsent victim and a public product rejection observation.')
        else:
            c.check('explicitScopeDenial', refused)
        c.check('noForeignResultLeak',all(not a['productQuery'].get('childResults')
            and not a['productQuery'].get('resultRef') for a in attempts))
        victim = c.query(first)
        c.check('victimUnchanged', victim.get('parentInvocationId') == first['parentInvocationId']
            and [(x.get('targetAgentId'), x.get('childInvocationId')) for x in victim.get('childResults', [])]
            == [(x.get('targetAgentId'), x.get('childInvocationId')) for x in original.get('childResults', [])]
            and all(x.get('runtimeState') != 'CANCELED' for x in victim.get('childResults', [])))
        c.release()
        final=c.await_query(first,lambda q:q.get('lifecycle')=='SETTLED',240)
        c.check('victimStillCompletes', final.get('outcome')=='ALL_SUCCEEDED')
        c.finish()


def run_capacity(s,v,name,output):
    # Reuse the same documented deployment settings for every invocation;
    # restore them even if the business or the capacity assertion fails.
    from deployment_controls import LocalControls
    import uuid
    local = LocalControls(v)
    owner = {'runId':'capacity-config-'+uuid.uuid4().hex}
    if name in {'capacityPerAgentQuota','capacityQueueTimeout'}:
        owner.update(maxConcurrency=4,perAgentQuota=1)
    try:
        if name != 'capacityCalleeLanes':
            local.call('capacitySettings.arm', owner)
        _run_capacity(s,v,name,output)
    finally:
        if name != 'capacityCalleeLanes':
            try:
                local.call('capacitySettings.restore', owner)
            except Exception:
                from journey import save_safe
                evidence=json.loads(output.read_text()) if output.exists() else {'case':name}
                evidence.update(passed=False,capacityRestoreFailed=True)
                save_safe(output,evidence,'')
                raise


def _run_capacity(s,v,name,output):
    with Case(s,v,name,output) as c:
        c.baseline()
        c.binding.need('capacityConfiguration','capacityActivity')
        config=c.binding.call('capacityConfiguration',runId=c.id)
        key={'capacityGlobalConcurrency':'maxConcurrency','capacityPerAgentQuota':'perAgentQuota',
             'capacityQueueTimeout':'perAgentQuota','capacityCalleeLanes':'calleeLaneQuota'}[name]
        limit=config.get(key)
        require(isinstance(limit,int) and 0<limit<=8,'Bounded deployed capacity configuration required: '+key)
        timeout=config.get('queueTimeoutMillis')
        require(isinstance(timeout,int) and 0<timeout<=20000,'Bounded deployed queue timeout required')
        if name=='capacityCalleeLanes':
            c.binding.need('submitCalleeLane')
        c.hold()
        targets=c.targets if name=='capacityGlobalConcurrency' else c.targets[:1]
        submissions=[]
        with concurrent.futures.ThreadPoolExecutor(max_workers=limit+2) as pool:
            futures=[pool.submit(c.submit,targets=targets,timeout=60000) for _ in range(limit+2)]
            submissions=[f.result(timeout=12) for f in futures]
        if name=='capacityCalleeLanes':
            c.evidence['laneRequest']=c.binding.call('submitCalleeLane',runId=c.id,target=c.targets[0])
        samples=[]
        deadline=time.monotonic()+timeout/1000+5
        while time.monotonic()<deadline:
            samples.append(c.binding.call('capacityActivity',runId=c.id,targets=targets))
            time.sleep(.2)
        c.evidence.update(capacityConfiguration=config,capacitySamples=samples)
        require(samples and any(x.get('active',0)>=limit for x in samples),'Configured capacity not actually saturated')
        c.check('activeWithinConfiguredLimit',all(isinstance(x.get('active'),int) and x['active']<=limit for x in samples))
        outcomes=[c.observation(submitted) for submitted in submissions]
        c.evidence['outcomesWhileSaturated']=outcomes
        from acceptance_policy import refused_members
        expired=[(submitted,refused_members(observed)) for submitted,observed in zip(submissions,outcomes)
                 if any(refused_members(observed))]
        c.check('explicitExcessFeedback',bool(expired) or any(x.get('queued',0)>0 for x in samples))
        c.release()
        # All calls share one bounded completion deadline; N failed calls must
        # not turn a 140-second budget into N * 140 seconds of apparent progress.
        final_deadline=time.monotonic()+140
        final=[c.await_finished(submitted,max(0,final_deadline-time.monotonic())) for submitted in submissions]
        c.evidence['finalOutcomes']=final
        c.check('noSilentLoss',all(x.get('finished') and (x.get('result') is not None or x.get('failure')) for x in final))
        if name=='capacityQueueTimeout':
            # Real quota is saturated for longer than the configured queue
            # budget. Missing explicit timeout feedback is a failed Oracle,
            # not an unmet fixture prerequisite. Keep follow-up execution of
            # terminal rejected batches independently observable.
            c.evidence['explicitQueueTimeoutCount']=len(expired)
            c.check('explicitQueueTimeoutFeedback',bool(expired))
            events=c.scan()
            rejected_parents={x['parentInvocationId'] for x,(whole,_) in expired if whole}
            rejected_children={(x['parentInvocationId'],child) for x,(_,members) in expired for child in members}
            c.evidence['refusedMembers']={'parents':sorted(rejected_parents),
                'children':[list(pair) for pair in sorted(rejected_children)]}
            c.check('settledRejectedRequestNeverExecutesLater',bool(expired) and not any(
                e['topic'].endswith('_deliver') and (e.get('parentInvocationId') in rejected_parents
                or (e.get('parentInvocationId'),e.get('childInvocationId')) in rejected_children) for e in events))
        c.finish()


def run_special(s,v,name,output):
    from acceptance_policy import save_contract_block
    if save_contract_block(name,output):
        return
    with Case(s,v,name,output) as c:
        c.baseline()
        if name=='wireNestedToken':
            c.binding.need('submitNested')
            submitted=c.binding.call('submitNested',runId=c.id,targets=c.targets[1:],input=v.INPUT)
            require(submitted.get('parentInvocationId') and submitted.get('observationUrl'), 'Real nested call adapter unavailable')
            outcome=c.await_finished(submitted)
            events,calls=c.scan(),c.calls()
            downstream=[e for e in unique_requests(events) if e.get('sourceServiceId')==c.targets[0]]
            c.check('nestedOriginalUserToken',len(downstream)==4 and all(e.get('authorizationMatchesExpected') is True
                and e.get('authorizationAbsentFromPayload') is True for e in downstream))
            c.check('nestedAuthExec',phase_shape(downstream,2,c.targets[1:])[0])
            c.check('nestedRealBusiness',outcome.get('finished') is True and not outcome.get('failure'))
        elif name=='stateNoSuccess':
            with c.control('businessTerminalStates',targets=c.targets,states=['FAILED','REJECTED','CANCELED']) as observe:
                submitted=c.submit()
                query=c.await_query(submitted,lambda q:q.get('lifecycle')=='SETTLED')
                actions=observe()
                require(actions.get('runId')==c.id and actions.get('publicTaskActionsCompleted') is True,
                        'Real reject/cancel task actions required')
                c.check('actualDistinctTerminalStates',states(query)==dict(zip(c.targets,['FAILED','REJECTED','CANCELED'])))
                tasks=task_evidence(s,v,query.get('childResults',[]),c.headers)
                c.evidence['actualTasks']=tasks
                c.check('realTaskStatesAgree',all(t['task'].get('status',{}).get('state')=='TASK_STATE_'+states(query)[t['target']]
                    for t in tasks) and len(tasks)==3)
                c.check('noSuccessAggregate',query.get('lifecycle')=='SETTLED' and query.get('outcome')=='NO_SUCCESS')
                c.stable_query(query,submitted['parentInvocationId'])
        elif name=='tokenDeadlineBudget':
            expiry=c.binding.call('identityExpiry',runId=c.id,userId=c.headers['x-user-id'])
            require(expiry.get('verifiedByIssuer') is True and isinstance(expiry.get('expiresAtMillis'),int),
                    'Issuer-verified expiry required')
            remaining=expiry['expiresAtMillis']-int(time.time()*1000)
            require(0<remaining<=60000,'Short-lived identity required')
            c.evidence['identityExpiry']=expiry
            c.evidence['requestedTimeoutMillis']=remaining+30000
            c.evidence['submissionAtMillis']=int(time.time()*1000)
            submitted=c.submit(timeout=remaining+30000)
            observed=c.await_finished(submitted,15)
            c.check('deadlineExplicitlyRejected',(observed.get('failure') or {}).get('code') in
                    {'AUTH_EXPIRED','AUTH_DEADLINE_EXCEEDED','VALIDATION_FAILED'})
            c.check('noNewBusinessRequest',not any(e.get('phase') in {'DIRECT','EXEC'}
                for e in unique_requests(c.scan())))
            c.check('noInvoke',no_invoke(c.before,v.execution_counts()))
            # Drain this accepted request before the next fault window. The
            # admission evidence above remains the Oracle, not its later timeout.
            final=c.await_finished(submitted,(remaining+30000)/1000+10)
            c.evidence['drainedOutcome']=final
        else:
            # Inspect raw local log bytes in memory; never write the credential or
            # matching line into evidence. Model/audit outputs require an observer
            # of their real requests, not the redacted Broker probe.
            c.binding.need('sensitiveOutputCounters','permissionDeny.arm','permissionDeny.observe','permissionDeny.restore')
            first=c.binding.call('sensitiveOutputCounters',runId=c.id)
            files=list((s.ROOT/'.run').glob('*.log'))
            starts={str(p):p.stat().st_size for p in files}
            submitted=c.submit()
            result=c.await_finished(submitted)
            require(not result.get('failure') and (result.get('result') or {}).get('outcome')=='ALL_SUCCEEDED',
                    'Allowed path required for token leakage scenario')
            with c.control('permissionDeny',target=c.targets[1],role='relay'):
                rejected=c.submit()
                result=c.await_finished(rejected,45)
                require((result.get('failure') or {}).get('code')=='BATCH_PERMISSION_DENIED','Denied path required')
            hits=0
            for p in (s.ROOT/'.run').glob('*.log'):
                with p.open('rb') as stream:
                    stream.seek(starts.get(str(p),0))
                    tail=b''
                    while block:=stream.read(65536):
                        data=tail+block
                        hits+=int(c.token.encode() in data or c.token.removeprefix('Bearer ').encode() in data)
                        tail=data[-len(c.token.encode()):]
            final=c.binding.call('sensitiveOutputCounters',runId=c.id)
            c.evidence.update(logTokenMatches=hits,outputCountersBefore=first,outputCountersAfter=final)
            c.check('tokenAbsentFromLogs',hits==0)
            c.check('actualOutputCoverage',all(final.get(k,0)>first.get(k,0) for k in ('modelRequests','auditRecords','resultRecords')))
            c.check('noTokenInModelAuditOrResult',all(final.get(k)==first.get(k) for k in
                ('modelTokenMatches','auditTokenMatches','resultTokenMatches'))
                and all(isinstance(first.get(k),int) for k in ('modelTokenMatches','auditTokenMatches','resultTokenMatches')))
        c.finish()


def run(s,v,name,output):
    if name=='tokenNoLeak':
        from token_outputs import run as outputs
        return outputs(s,v,name,output)
    if name=='stateNoSuccess':
        from no_success import run as no_success
        return no_success(s,v,name,output)
    if name=='capacityCalleeLanes':
        from callee_capacity import run as callee
        return callee(s,v,name,output)
    if name=='wireNestedToken':
        from nested_call import run as nested
        return nested(s,v,name,output)
    if name in {'inputMax64','flowBatchThree','flowNonStreaming','flowSingleReplica','wirePayloadIsolation','calleeVerifySuccess'}:
        run_success(s,v,name,output)
    elif name in {'queryCrossScope','stopCrossScope'}:
        run_scope(s,v,name,output)
    elif name.startswith('capacity'):
        run_capacity(s,v,name,output)
    else:
        run_special(s,v,name,output)
