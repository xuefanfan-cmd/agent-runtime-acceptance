"""Phase-specific crash/dispatch tests using witnessed external send barriers.

The barrier must distinguish not-forwarded from forwarded-with-ACK-lost. An
arbitrary timeout or stopped process is never evidence of a send outcome.
"""
import json
import time
from case_runtime import Case, require, wait_for, unique_requests, children, no_invoke

SCENARIOS = {
    'recoveryApprovedUnsent': ('EXEC', 'UNSENT', 'restart'),
    'recoveryExpiredUnsent': ('EXEC', 'UNSENT', 'expire'),
    'recoveryExpiredDenied': ('EXEC', 'UNSENT', 'expire-deny'),
    'recoveryExecUnknown': ('EXEC', 'UNKNOWN', 'restart'),
    'recoveryDirectUnsent': ('DIRECT', 'UNSENT', 'restart'),
    'recoveryDirectUnknown': ('DIRECT', 'UNKNOWN', 'restart'),
    'recoveryPendingResult': ('RESPONSE', 'HELD', 'restart'),
    'dispatchRetryable': ('EXEC', 'RETRYABLE', 'release'),
    'dispatchPermanent': ('EXEC', 'PERMANENT', 'release'),
    'dispatchUnknown': ('EXEC', 'UNKNOWN', 'release'),
    'stopUnknown': ('EXEC', 'UNKNOWN', 'stop'),
    'stopRace': ('EXEC', 'UNSENT', 'race'),
    'tokenExpireBeforeDirect': ('DIRECT', 'UNSENT', 'token-expire'),
    'tokenExpireBeforeExec': ('EXEC', 'UNSENT', 'token-expire'),
}
CASES = set(SCENARIOS)


def run(s, v, name, output):
    if name == 'dispatchPermanent':
        from permanent_send import run as permanent
        return permanent(s,v,name,output)
    if name in {'tokenExpireBeforeDirect','tokenExpireBeforeExec'}:
        from token_expiry_gate import run as token_expiry
        return token_expiry(s,v,name,output)
    if name in {'recoveryDirectUnsent','recoveryApprovedUnsent','recoveryExpiredUnsent','recoveryExpiredDenied'}:
        from pre_submit_recovery import run as pre_submit
        return pre_submit(s,v,name,output)
    if name == 'recoveryPendingResult':
        from pending_result import run as pending
        return pending(s,v,name,output)
    phase, fault, action = SCENARIOS[name]
    with Case(s, v, name, output) as c:
        c.baseline()
        targets = c.targets[:1] if phase == 'DIRECT' else c.targets
        target = targets[0] if phase == 'DIRECT' else targets[1]
        c.binding.need('sendBarrier.arm', 'sendBarrier.observe', 'sendBarrier.restore')
        if action.startswith('expire'):
            from full_stack import process_environment
            from owned_restart import restart
            driver=s.lifecycle_driver
            env=process_environment(driver.owned('relay'))
            try:original_ttl=int(env.get('DEMO_APPROVAL_TTL_SECONDS','1800'))
            finally:env.clear()
            ttl=10
            c.restorers.append(lambda:restart(driver,s.ROOT,'relay',driver.owned('relay'),
                c.evidence.setdefault('ttlTransitions',[]),approval_ttl=original_ttl))
            restart(driver,s.ROOT,'relay',driver.owned('relay'),
                c.evidence.setdefault('ttlTransitions',[]),approval_ttl=ttl)
        if action == 'token-expire':
            c.binding.need('identityExpiry')
        with c.control('sendBarrier', phase=phase, target=target, outcome=fault) as observe:
            submitted = c.submit(targets=targets, timeout=180000)
            parent = submitted['parentInvocationId']
            witness = wait_for(observe, lambda x: x.get('parentInvocationId') == parent
                and x.get('phase') == phase and x.get('hit') is True
                and (fault != 'UNKNOWN' or x.get('ackSuppressed') is True), 35)
            require(witness.get('parentInvocationId') == parent and witness.get('phase') == phase
                    and witness.get('hit') is True and witness.get('targetAgentId') == target,
                    'Requested send-stage barrier not reached')
            require(witness.get('outcome') == fault,
                    'Barrier did not witness the specified send outcome')
            if fault in {'UNSENT', 'RETRYABLE', 'PERMANENT'}:
                require(witness.get('forwarded') is False, 'Cannot claim definitely unsent')
            if fault == 'UNKNOWN':
                require(witness.get('forwarded') is True and witness.get('ackSuppressed') is True,
                        'Unknown-send case requires actual forwarded bytes and lost acknowledgment')
                require(witness.get('brokerResponseCode')==0,
                        'Broker must accept the original request before its ACK is discarded')
            c.evidence['barrierWitness'] = witness
            original = c.query(submitted)
            c.stable_query(original, parent, targets)
            require(len(children(original))==len(targets)
                and children(original).get(target,{}).get('childInvocationId')==witness.get('childInvocationId'),
                'Public product query must independently identify the held original child')
            before = c.scan()
            original_ids = {e['messageId'] for e in unique_requests(before)}
            physical_before = {(e['topic'], e['queue'], e['offset']) for e in before}
            original_children = children(original)
            if phase == 'EXEC':
                permission = [e for e in c.calls()['relay'] if e['path'].endswith('/invocations:check')]
                require(len(permission) >= len(targets) and all(e.get('allAllowed') is True for e in permission),
                        'EXEC precondition needs all actual allows')
            if fault == 'RETRYABLE':
                original=c.await_query(submitted,lambda q:children(q).get(target,{}).get('dispatchState')=='RETRYABLE',10)
                c.check('transientFailureVisible',children(original).get(target,{}).get('dispatchState')=='RETRYABLE')
            if action.startswith('expire'):
                verdicts=[e for e in before if e.get('eventType')=='A2A_AUTH_VERDICT' and e.get('allowed') is True]
                require(len({e.get('correlationId') for e in verdicts})==len(targets),
                    'Original real allows required to measure approval expiry')
                expires = max(e['storeTimestamp'] for e in verdicts)/1000 + ttl
                require(expires - time.time() <= 45, 'Approval expiry outside bounded case duration')
                wait_for(time.time, lambda now: now > expires + .1, 46)
                c.check('approvalReallyExpired', time.time() > expires)
            if action == 'token-expire':
                expiry = c.binding.call('identityExpiry', runId=c.id, userId=c.headers['x-user-id'])
                require(expiry.get('verifiedByIssuer') is True and isinstance(expiry.get('expiresAtMillis'), int),
                        'Issuer-verified token expiry required')
                expires = expiry['expiresAtMillis']/1000
                require(0 < expires-time.time() <= 45, 'Short-lived real identity required')
                wait_for(time.time, lambda now: now > expires + .1, 46)
                c.evidence['identityExpiry'] = expiry
            if action == 'expire-deny':
                c.binding.need('permissionDeny.arm', 'permissionDeny.restore', 'permissionDeny.observe')
                c.binding.call('permissionDeny.arm', runId=c.id, target=target, role='relay')
                c.restorers.append(lambda: c.binding.call('permissionDeny.restore', runId=c.id,
                                                         target=target, role='relay'))
                deny = c.binding.call('permissionDeny.observe', runId=c.id, target=target, role='relay')
                require(deny.get('permission') == 'DENY', 'Revocation did not take effect')
            if action in {'restart', 'expire', 'expire-deny'}:
                c.restart_caller()
            if action in {'stop', 'race'}:
                import concurrent.futures
                rpc_before = v.rdc_observations()
                if action == 'race':
                    with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
                        stopped = pool.submit(v.request, 'http://127.0.0.1:18191/demo/batches/' + parent + '/stop-not-started', {})
                        released = pool.submit(c.binding.call, 'sendBarrier.restore', runId=c.id,
                                               phase=phase, target=target, outcome=fault)
                        require(stopped.result(timeout=10)[0] == 200, 'Stop operation unavailable')
                        released.result(timeout=10)
                else:
                    status, _ = v.request('http://127.0.0.1:18191/demo/batches/' + parent + '/stop-not-started', {})
                    require(status == 200, 'Stop operation unavailable')
                after_stop = c.query(submitted)
                calls = v.rdc_delta(rpc_before, v.rdc_observations())
                c.evidence['stopPermissionRpcObserved'] = any(e['path'].endswith('/invocations:check')
                    for rows in calls.values() for e in rows)
                if action == 'stop':
                    c.check('unknownNotCanceled', children(after_stop).get(target, {}).get('dispatchState') == 'UNRESOLVED'
                            and children(after_stop).get(target, {}).get('runtimeState') != 'CANCELED')
                c.evidence['afterStop'] = after_stop
        if fault=='UNKNOWN':
            # Keep observing a real retry window even if UNRESOLVED appears at once.
            query=c.await_query(submitted,lambda q:False,12)
        else:
            query = c.await_query(submitted, lambda q: q.get('lifecycle') == 'SETTLED', 60)
        events = c.scan()
        c.evidence['finalSendWitness'] = observe()
        new = [e for e in unique_requests(events) if e.get('messageId') not in original_ids]
        physical_new = [e for e in events if e['topic'].endswith('_req') and
                        (e['topic'],e['queue'],e['offset']) not in physical_before]
        c.stable_query(query, parent, targets)
        c.check('childIdsSurvive', set(children(query)) == set(original_children) and all(
            children(query)[t].get('childInvocationId') == original_children[t].get('childInvocationId') for t in original_children))
        protected={t:x for t,x in original_children.items() if t!=target and x.get('dispatchState')=='DISPATCHED'}
        c.check('alreadySentSiblingsPreserved',all(children(query).get(t,{}).get('dispatchState')=='DISPATCHED'
            and (not x.get('runtimeTaskId') or children(query)[t].get('runtimeTaskId')==x['runtimeTaskId'])
            and children(query)[t].get('runtimeState')!='CANCELED' for t,x in protected.items()))
        if fault == 'UNKNOWN':
            final_witness=observe()
            c.evidence['finalSendWitness']=final_witness
            c.check('unknownNoSecondProducerAttempt',final_witness.get('physicalSendAttempts')==1)
            c.check('unknownNeverReplayed', not any(e.get('targetServiceId') == target
                and e.get('phase') == phase for e in physical_new))
            c.check('unknownPreserved', children(query).get(target, {}).get('dispatchState') == 'UNRESOLVED')
        elif fault == 'PERMANENT':
            c.check('permanentFailureRetained', children(query).get(target, {}).get('dispatchState') == 'FAILED')
            c.check('permanentNotRetried', not any(e.get('targetServiceId') == target
                and e.get('phase') == phase for e in physical_new))
        elif action == 'token-expire':
            c.check('expiredTokenDoesNotSendNewBusiness', not any(e.get('phase') == phase for e in new))
            c.check('expirationVisible', 'AUTH_EXPIRED' in json.dumps(query))
            require(False, 'Transport held a send already initiated by SDK; need a pre-submit token expiry gate')
        elif action == 'expire-deny':
            c.check('reauthOriginalTargets', {e.get('targetServiceId') for e in new if e.get('phase') == 'AUTH'} == set(targets))
            c.check('denialDoesNotShrinkBatch', not any(e.get('phase') == 'EXEC' for e in new)
                    and 'BATCH_PERMISSION_DENIED' in json.dumps(query))
        elif action == 'race':
            leaf = children(query).get(target, {})
            delivered = [e for e in events if e['topic'].endswith('_deliver') and e.get('targetServiceId') == target]
            c.check('raceRespectsSentFact', leaf.get('runtimeState') != 'CANCELED' if delivered
                    else leaf.get('runtimeState') == 'CANCELED')
            c.check('noExtraLogicalDispatch', len({e.get('messageId') for e in unique_requests(events, 'EXEC')
                if e.get('targetServiceId') == target}) <= 1)
        else:
            c.check('originalWorkCompletes', query.get('outcome') == 'ALL_SUCCEEDED')
            if action == 'expire':
                c.check('expiredApprovalTriggersFullAuth', {e.get('targetServiceId') for e in new
                    if e.get('phase') == 'AUTH'} == set(targets))
            if phase == 'DIRECT':
                c.check('directModeSurvives', all(e.get('phase') == 'DIRECT' for e in unique_requests(events)))
            if action == 'restart' and phase == 'EXEC':
                c.check('validApprovalNoReauth', not any(e.get('phase') == 'AUTH' for e in new))
        c.finish()
