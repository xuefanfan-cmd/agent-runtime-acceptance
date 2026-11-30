"""Expire a real issuer token while an original intent is held before SDK send."""
import time
from case_runtime import Case, require, wait_for, unique_requests, no_invoke
from identity_controls import issue_short, introspect
from owned_restart import restart
from journey import register_secret


def run(s, v, name, output):
    from acceptance_policy import save_contract_block
    if save_contract_block(name, output):
        return
    phase = 'DIRECT' if name == 'tokenExpireBeforeDirect' else 'EXEC'
    with Case(s, v, name, output) as c:
        driver = s.lifecycle_driver
        transitions = c.evidence.setdefault('transitions', [])
        c.restorers.append(lambda: restart(driver, s.ROOT, 'mainplan', driver.owned('mainplan'),
            transitions, submit_gate=False, repair_interval=5))
        restart(driver, s.ROOT, 'mainplan', driver.owned('mainplan'), transitions,
                submit_gate=True, repair_interval=300)
        c.token = issue_short()
        register_secret(c.token)
        c.headers['x-origin-authorization'] = c.token
        import os
        os.environ['FEAT096_EXPECTED_AUTHORIZATION'] = c.token
        for port in (18097,18098):
            status, observed = v.request(f'http://127.0.0.1:{port}/_demo/expected-authorization', {}, c.headers)
            require(status == 200 and observed.get('configured'), 'Original token observer required')
        identity = introspect(c.token)
        require(identity.get('active') is True, 'Real active short-lived identity required')
        expires = identity['exp']
        c.evidence['issuerVerifiedExpiry'] = expires
        c.baseline()
        targets = c.targets[:1] if phase == 'DIRECT' else c.targets
        def gate(action):
            status, value = v.request('http://127.0.0.1:18191/demo/submit-gate',
                {'id':c.id,'action':action,'phase':phase,'targets':targets})
            require(status == 200, 'Original pre-SDK gate required')
            return value
        gate('arm')
        # Deadline initially fits the issuer budget. Holding the original intent
        # tests expiry in flight, separately from admission budget validation.
        remaining = int((expires-time.time())*1000)-3000
        require(15000 < remaining < 60000, 'Sufficient verified short-lived token budget required')
        submitted = c.submit(targets=targets, timeout=remaining)
        hit = wait_for(lambda:gate('observe'),lambda w:bool(w.get('hits')),20)
        c.evidence['preSubmitWitness'] = hit
        require(hit.get('hits') and all(r['delegateInvoked'] is False and r['phase']==phase
            and r['parentInvocationId']==submitted['parentInvocationId'] for r in hit['hits']),
            'Original pre-send intent must be reached')
        before = c.scan()
        require(not unique_requests(before, phase), 'Business must not enter Broker before gate release')
        wait_for(time.time, lambda now: now > expires+1, 65)
        expired = introspect(c.token)
        require(expired.get('active') is False, 'Issuer must independently confirm expiry')
        c.evidence['issuerConfirmsExpired'] = True
        gate('release')
        result = c.await_finished(submitted, 20)
        query = c.await_query(submitted, lambda q:False, 8)
        events, calls = c.scan(), c.calls()
        c.check('expiredTokenDoesNotSendNewBusiness', not unique_requests(events,phase))
        c.check('expiredTokenDoesNotInvoke', no_invoke(c.before,v.execution_counts()))
        c.check('expirationVisible', 'AUTH_EXPIRED' in str(query) or
                (result.get('failure') or {}).get('code') == 'AUTH_EXPIRED')
        c.check('noReplacementCredential', all(e.get('authorizationMatchesExpected') is True
            for e in unique_requests(events)))
        c.evidence['observedIdentityChecks'] = calls
        c.finish()
