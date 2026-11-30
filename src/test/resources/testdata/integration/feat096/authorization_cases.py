"""Real authorization changes, audit/dependency faults and receiver re-verification."""
import json
from case_runtime import Case, require, wait_for, no_invoke, unique_requests, states
from protocol_cases import approve, inject

FAULTS = {'authRdcDatabase': ('rdcDatabase', 'RDC_UNAVAILABLE'),
          'authIdentityDependency': ('identityDependency', 'IAM_UNAVAILABLE'),
          'authAuditFailure': ('auditDependency', 'AUDIT_UNAVAILABLE'),
          'authValidationError': ('invalidAuthorizationInput', 'VALIDATION_FAILED'),
          'authBypassed': ('authorizationBypassed', None),
          'calleeVerifyFailure': ('identityRevocation', None),
          'calleeAuditFailure': ('auditDependency', 'AUDIT_UNAVAILABLE'),
          'approvalSaveFailure': ('approvalStoreWrite', None)}
CASES = set(FAULTS) | {'authRevokeNextBatch', 'directRevokeNextRequest',
                     'approvalRevokeAfterAllow', 'approvalRelaySwitch'}


def run_fault(s, v, name, output):
    if name=='authValidationError':
        from validation_failure import run
        return run(s,v,name,output)
    if name == 'authBypassed':
        from bypassed_case import run
        return run(s,v,name,output)
    if name == 'approvalSaveFailure':
        from approval_save import run
        return run(s,v,name,output)
    control_name, expected = FAULTS[name]
    with Case(s, v, name, output) as c:
        c.baseline()
        receiver = name.startswith('callee')
        if receiver:
            # Freeze only the real callee verification socket; release after the
            # real identity/audit dependency has been changed. Never edit verdicts.
            c.binding.need('calleeVerifyBarrier.arm', 'calleeVerifyBarrier.observe',
                           'calleeVerifyBarrier.restore')
        def execute(observe):
            submitted = c.submit()
            outcome = c.await_finished(submitted, 60)
            query = c.query(submitted)
            events, calls = c.scan(), c.calls()
            hit = observe()
            c.evidence['faultObservation'] = hit
            require(hit.get('runId') == c.id and hit.get('hits', 0) > 0,
                    'Requested dependency failure was not reached; earlier rejection blocks this case')
            permission = [e for e in calls['relay'] if e['path'].endswith('/invocations:check')]
            failure = outcome.get('failure') or {}
            if expected:
                c.check('specificErrorPreserved', expected in json.dumps(query) or failure.get('code') == expected)
            else:
                c.check('explicitFailure', bool(failure) or any(x in {'FAILED', 'REJECTED'} for x in states(query).values()))
            if name == 'authBypassed':
                c.check('realBypassedDecision', any(e.get('code') == 'BYPASSED'
                    or any(r.get('code') == 'BYPASSED' for r in e.get('results', [])) for e in permission))
            if name == 'approvalSaveFailure':
                c.check('rdcActuallyAllowed', bool(permission) and all(e.get('allAllowed') is True for e in permission))
                c.check('noPublishedAllow', not any(e.get('eventType') == 'A2A_AUTH_VERDICT'
                    and e.get('allowed') is True for e in events))
            c.check('noExec', not unique_requests(events, 'EXEC'))
            c.check('noDirectFallback', not unique_requests(events, 'DIRECT'))
            c.check('zeroDelivery', not any(e['topic'].endswith('_deliver') for e in events))
            c.check('zeroInvoke', no_invoke(c.before, v.execution_counts()))
            c.check('noSuccessfulAdmission', query.get('lifecycle') not in {'ADMITTED', 'DISPATCHING', 'ACTIVE'}
                    and query.get('outcome') not in {'ALL_SUCCEEDED', 'PARTIAL_FAILURE'})
            c.check('finishedFailureVisible',outcome.get('finished') is True and bool(failure))
        if not receiver:
            with c.control(control_name, target=c.targets[1], role='relay') as observe:
                execute(observe)
            # A failed approval write must not leave a usable approval after recovery.
            if name == 'approvalSaveFailure':
                original = c.evidence['submissions'][0]['submission']
                request = next((e for e in unique_requests(c.evidence['events'], 'AUTH')
                                if e.get('targetServiceId') == c.targets[1]), None)
                require(request and request.get('childInvocationId'), 'Original AUTH association missing')
                sent = inject(c, c.targets[1], original['parentInvocationId'], request['childInvocationId'], 'EXEC')
                events = wait_for(c.scan, lambda es: any(e.get('correlationId') == sent
                    and e.get('allowed') is False for e in es), 20)
                c.check('failedApprovalNotUsableAfterRecovery', any(e.get('correlationId') == sent
                    and e.get('code') == 'NO_APPROVAL' for e in events))
        else:
            with c.control('calleeVerifyBarrier', target=c.targets[1]) as gate:
                submitted = c.submit()
                hit = wait_for(gate, lambda h: h.get('hits', 0) > 0, 30)
                require(hit.get('runId') == c.id and hit.get('hits', 0) > 0, 'Callee verification barrier not reached')
                with c.control(control_name, target=c.targets[1], role='callee') as observe:
                    c.binding.call('calleeVerifyBarrier.restore', runId=c.id, target=c.targets[1])
                    outcome = c.await_finished(submitted, 140)
                    query = c.query(submitted)
                    calls = c.calls()
                    actual = observe()
                    c.evidence['faultObservation'] = actual
                    checks = [e for e in calls['callee'] if e['path'].endswith('/identities:verify')
                              and e.get('correlation', {}).get('agentId') == c.targets[1]]
                    c.check('receiverFaultHit', actual.get('runId') == c.id and actual.get('hits', 0) > 0)
                    c.check('receiverRejectsBeforeInvoke', bool(checks) and any(e.get('httpStatus') != 200
                        or e.get('identityResult') != 'OK' for e in checks)
                        and no_invoke(c.before, v.execution_counts(), [c.targets[1]]))
                    c.check('receiverErrorVisible', (expected in json.dumps(query) if expected else any(
                        code in json.dumps(query) for code in ('AUTH_INVALID', 'AUTH_EXPIRED', 'AUTH_MISSING'))))
                    c.stable_query(query, submitted['parentInvocationId'])
                    c.check('executedSiblingsNotRolledBack', all(child.get('runtimeState') != 'CANCELED'
                        for child in query.get('childResults', []) if child.get('runtimeTaskId')
                        and child.get('targetAgentId') != c.targets[1]))
        c.finish()


def run_revoke(s, v, name, output):
    with Case(s, v, name, output) as c:
        c.baseline()
        target = c.targets[0] if name == 'directRevokeNextRequest' else c.targets[1]
        c.binding.need('permissionDeny.arm', 'permissionDeny.observe', 'permissionDeny.restore')
        approved = name == 'approvalRevokeAfterAllow'
        single = name == 'directRevokeNextRequest'
        if single:
            from full_stack import process_environment
            from owned_restart import restart
            driver = c.binding.local.owned()
            original_env = process_environment(driver.owned('mainplan'))
            try:
                original_timeout = int(original_env.get('AGENT_BUS_RESPONSE_TIMEOUT_MS', '60000'))
            finally:
                original_env.clear()
            require(original_timeout in {60000, 240000}, 'Restorable caller response budget required')
            c.restorers.append(lambda: restart(driver, s.ROOT, 'mainplan', driver.owned('mainplan'),
                c.evidence.setdefault('budgetTransitions', []), response_timeout=original_timeout))
            restart(driver, s.ROOT, 'mainplan', driver.owned('mainplan'),
                    c.evidence.setdefault('budgetTransitions', []), response_timeout=240000)
        if approved:
            parent, child = c.id + '-parent', c.id + '-child'
            approval_correlation = approve(c, target, parent, child)
        else:
            first = c.submit(single=single, targets=[target] if single else c.targets, timeout=240000)
            result = c.await_finished(first, 260)
            require(not result.get('failure') and (result.get('result') or {}).get(
                'remoteState' if single else 'outcome') == ('TASK_STATE_COMPLETED' if single else 'ALL_SUCCEEDED'),
                'Initial successful call prerequisite unavailable')
        checkpoint, rpc_before, before = s.broker('checkpoint'), v.rdc_observations(), v.execution_counts()
        with c.control('permissionDeny', target=target, role='relay') as observe:
            changed = observe()
            require(changed.get('target') == target and changed.get('permission') == 'DENY',
                    'Real permission change was not observed')
            if approved:
                sent = inject(c, target, parent, child, 'EXEC', {'correlationId': approval_correlation})
                after = wait_for(v.execution_counts, lambda rows: rows[target]['invoked'] > before[target]['invoked'], 30)
            else:
                second = c.submit(single=single, targets=[target] if single else c.targets)
                result = c.await_finished(second, 45)
                after = v.execution_counts()
                c.check('newRequestRejected', (result.get('failure') or {}).get('code') in
                        {'BATCH_PERMISSION_DENIED', 'CALLER_NOT_AUTHORIZED'})
                c.check('noBusinessAfterRevocation', no_invoke(before, after))
            calls = v.rdc_delta(rpc_before, v.rdc_observations())
            scan = s.broker('scan', checkpoint=checkpoint)
            require(scan.get('complete') is True, 'Complete post-revocation window required')
            events = scan['events']
            permissions = [e for e in calls['relay'] if e['path'].endswith('/invocations:check')]
            c.evidence.update(afterRevocationEvents=events, afterRevocationCalls=calls)
            if approved:
                c.check('validApprovalDoesNotRecheckPermission', not permissions)
                c.check('approvedExecActuallyDelivered', any(e.get('correlationId') == approval_correlation
                    and e['topic'].endswith('_deliver') for e in events))
                c.check('businessContinuedUnderValidApproval', after[target]['invoked'] > before[target]['invoked'])
            else:
                c.check('newPermissionCheck', bool(permissions) and any(
                    e.get('correlation', {}).get('targetAgentIds') == [target]
                    and e.get('allAllowed') is False for e in permissions))
                c.check('noExecAfterDeniedBatch', not unique_requests(events, 'EXEC'))
        c.finish()


def run_switch(s, v, name, output):
    with Case(s, v, name, output) as c:
        c.baseline()
        target, parent, child = c.targets[0], c.id+'-parent', c.id+'-child'
        c.binding.need('relaySwitch.arm', 'relaySwitch.observe', 'relaySwitch.restore')
        approve(c, target, parent, child)
        before = v.rdc_observations()
        with c.control('relaySwitch', parent=parent, target=target) as observe:
            switched = observe()
            require(switched.get('oldInstance') and switched.get('newInstance')
                    and switched['oldInstance'] != switched['newInstance'], 'Two real relay instances required')
            sent = inject(c, target, parent, child, 'EXEC')
            events = wait_for(c.scan, lambda es: any(e.get('correlationId') == sent
                and e['topic'].endswith('_deliver') for e in es), 30)
            hit = observe()
            c.check('secondRelayConsumedExec', hit.get('consumedMessageId') == sent
                    and hit.get('consumerInstance') == switched['newInstance'])
            c.check('sharedApprovalUsed', any(e.get('correlationId') == sent
                and e['topic'].endswith('_deliver') for e in events))
            calls = v.rdc_delta(before, v.rdc_observations())
            c.check('noPermissionRecheck', not any(e['path'].endswith('/invocations:check')
                for rows in calls.values() for e in rows))
        c.finish()


def run(s, v, name, output):
    if name in FAULTS:
        run_fault(s, v, name, output)
    elif name == 'approvalRelaySwitch':
        from relay_switch import run as switch
        switch(s,v,name,output)
    else:
        run_revoke(s, v, name, output)
