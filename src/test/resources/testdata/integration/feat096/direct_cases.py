"""Single-message DIRECT success and independently injected authorization failures."""
from contextlib import nullcontext
import os

from case_runtime import Case, require, no_invoke, unique_requests
from journey import phase_shape, related_rpc

ERRORS = {'Deny': 'CALLER_NOT_AUTHORIZED', 'Invalid': 'AUTH_INVALID',
          'Expired': 'AUTH_EXPIRED', 'RdcDown': 'RDC_UNAVAILABLE',
          'RdcTimeout': 'RDC_UNAVAILABLE', 'RdcDatabase': 'RDC_UNAVAILABLE',
          'IdentityDependency': 'IAM_UNAVAILABLE', 'AuditDown': 'AUDIT_UNAVAILABLE'}
CASES = {prefix + suffix for prefix in ('directOutcome', 'directBatchOne')
         for suffix in ('Allow', *ERRORS)}


def run(s, v, name, output):
    single = name.startswith('directOutcome')
    suffix = name.removeprefix('directOutcome' if single else 'directBatchOne')
    with Case(s, v, name, output) as c:
        if single and suffix == 'Allow':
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
        target = c.targets[0]
        c.baseline([target])
        headers = dict(c.headers)
        if suffix in {'Invalid', 'Expired'}:
            key = 'FEAT096_' + suffix.upper() + '_AUTHORIZATION'
            require(bool(os.environ.get(key)), 'Missing negative identity: ' + key)
            headers['x-origin-authorization'] = os.environ[key]
            if suffix=='Expired':
                from identity_controls import introspect
                c.evidence['issuerConfirmsExpired']=introspect(os.environ[key]).get('active') is False
                require(c.evidence['issuerConfirmsExpired'],'Issuer must verify negative token is expired')
        controls = {'Deny': 'permissionDeny', 'RdcDatabase': 'rdcDatabase',
                    'IdentityDependency': 'identityDependency', 'AuditDown': 'auditDependency'}
        control = (c.transport_fault('disconnect' if suffix == 'RdcDown' else 'silence')
                   if suffix in {'RdcDown', 'RdcTimeout'} else
                   c.control(controls[suffix], target=target, role='relay') if suffix in controls else nullcontext())
        with control as observation:
            submitted = c.submit(single=single, targets=[target], headers=headers,
                                 timeout=240000 if suffix == 'Allow' and not single else 60000)
            result = c.await_finished(submitted, 45 if suffix != 'Allow' else 260)
            events, calls = c.scan(), c.calls()
            if single and suffix != 'Allow':
                from single_query import observe as observe_query
                durable = observe_query(v, submitted, events)
                c.evidence['singlePersistentQuery'] = durable
                c.evidence['queryStatus'] = durable['httpStatus']
                query = durable['productQuery']
            else:
                query = c.query(submitted) if not single else {}
            requests = unique_requests(events)
            shape, _, _ = phase_shape([e for e in events if e['topic'].endswith('_req')], 1, [target])
            permission = [e for e in calls['relay'] if e['path'].endswith('/invocations:check')]
            c.check('oneDirectNoAuthExec', shape)
            c.check('relayChecksExactlyOnce', len(permission) == 1)
            c.check('callerDoesNotCheckPermission', not any(e['path'].endswith('/invocations:check')
                                                           for e in calls['caller']))
            after = v.execution_counts()
            if observation:
                hit = observation()
                c.evidence['faultObservation'] = hit
                require(hit.get('runId') == c.id and hit.get('hits', 0) > 0,
                        'Requested fault was not reached; preserve partial observations')
            if suffix == 'Allow':
                c.check('finishedWithoutFailure', result.get('finished') is True and not result.get('failure'))
                c.check('actualRelayAllow', len(permission) == 1 and permission[0].get('allAllowed') is True
                        and permission[0].get('httpStatus') == 200 and all(
                            r.get('allowed') is True and r.get('code') != 'BYPASSED'
                            for r in permission[0].get('results', []))
                        and len(permission[0].get('results', [])) == 1)
                c.check('actualBusiness', after[target]['invoked'] == c.before[target]['invoked'] + 1
                        and no_invoke(c.before, after, c.targets[1:]))
                c.check('realCompletedResult', (result.get('result') or {}).get('remoteState') == 'TASK_STATE_COMPLETED'
                        if single else query.get('outcome') == 'ALL_SUCCEEDED'
                        and len(query.get('childResults', [])) == 1
                        and query['childResults'][0].get('runtimeState') == 'COMPLETED')
                delivered = [e for e in events if e['topic'].endswith('_deliver')]
                c.check('originalParametersAndIdentity', bool(delivered) and all(
                    e.get('contextId') == c.id and e.get('targetServiceId') == target
                    and e.get('authorizationMatchesExpected') is True for e in delivered))
            else:
                expected = ERRORS[suffix]
                # FEAT §4/§6.4 requires visible, retained failure; it does not
                # require callBatch to throw a top-level exception.
                failures = [result.get('failure') or {}] + [
                    child.get('failure') or {} for child in
                    (result.get('result') or {}).get('childResults', [])]
                failure = next((f for f in failures if f.get('code')), {})
                denied = [d for f in failures for d in (f.get('denialDetails') or [])]
                c.check('explicitFailure', result.get('finished') is True and (
                    failure.get('code') in {'CALLER_NOT_AUTHORIZED', 'BATCH_PERMISSION_DENIED'}
                    if suffix == 'Deny' else failure.get('code') == expected))
                if suffix == 'Deny':
                    c.check('denialDetails', any(f.get('decisionId') for f in failures) and any(
                        isinstance(d, dict) and d.get('agentId') == target and d.get('stage')
                        and d.get('code') == expected for d in denied))
                c.check('zeroDelivery', not any(e['topic'].endswith('_deliver') for e in events))
                c.check('zeroInvoke', no_invoke(c.before, after))
                c.check('durableFailureQueryable', c.evidence['queryStatus'] == 200 and bool(query)
                        and query.get('outcome') not in {'ALL_SUCCEEDED', 'PARTIAL_FAILURE'}
                        and expected in __import__('json').dumps(query))
                c.check('realDependencyReason', bool(permission) and any(
                    e.get('code') == expected or (suffix in {'RdcDown', 'RdcTimeout'}
                    and e.get('faultId') == c.id and e.get('upstreamContacted') is False)
                    or any(r.get('code') == expected for r in e.get('results', [])) for e in permission))
        c.finish()
