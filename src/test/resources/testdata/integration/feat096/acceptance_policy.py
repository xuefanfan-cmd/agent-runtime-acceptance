"""FEAT096 review policy: behavioral Oracles and explicit contract gates.

No service calls or environment-dependent opt-in. Remove a gate only after the
listed contract/observation boundary has been reviewed and implemented.
"""
CONTRACT_BLOCKS = {
    'streamOverQuota': 'A8 requires excess subscriptions to be refused; quota dimension, configurable limit and observation boundary are not frozen. Do not invent an eight-connection limit.',
    'tokenDeadlineBudget': 'TBD-07: freeze the trusted expiry input and task-budget rule; issuer introspection alone does not establish the product input contract.',
    'tokenExpireBeforeDirect': 'TBD-07: trusted expiry input and a product send-boundary gate are required; the pre-SDK gate conflates token expiry with the task deadline.',
    'tokenExpireBeforeExec': 'TBD-07: trusted expiry input and a product send-boundary gate are required; the pre-SDK gate conflates token expiry with the task deadline.',
    'tokenTerminalCleanup': 'TBD-07: freeze the cleanup boundary and public credential-disposition observation; a finite observation does not prove permanent retention.',
    'tokenUnresolvedRetention': 'TBD-07: freeze bounded retention/disposition and public reconciliation evidence; do not invent a retention duration.',
}


def blocked_result(name):
    reason = CONTRACT_BLOCKS.get(name)
    return None if reason is None else {
        'case': name, 'status': 'BLOCKED', 'passed': False,
        'blockingReason': reason, 'checks': {}, 'sutExecuted': False,
    }


def save_contract_block(name, output):
    result = blocked_result(name)
    if result is None:
        return False
    from journey import save_safe
    save_safe(output, result, '')
    return True


def finalize(evidence):
    """A proven violation wins over deferred checks; deferred never means PASS."""
    checks = evidence.get('checks', {})
    deferred = evidence.get('notEvaluatedChecks', {})
    if any(value is not True for value in checks.values()):
        status = 'FAIL'
    elif deferred or not checks:
        status = 'BLOCKED'
    else:
        status = 'PASS'
    evidence.update(status=status, passed=status == 'PASS')
    if status == 'BLOCKED':
        evidence['blockingReason'] = '; '.join(deferred.values()) or 'No Oracle evaluated'
    return evidence


def refused_members(observed):
    """Return (whole-call refusal, explicitly failed unsent child IDs).

    Called only after real, configured capacity saturation. Accept future-level
    failures and batch child failures without prescribing an error-code enum.
    Pending/unknown send state is never a definite rejection witness.
    """
    if observed.get('finished') is not True:
        return False, set()
    failure = observed.get('failure') or {}
    result = observed.get('result') or {}
    rows = result.get('childResults') or []
    unknown = any(row.get('dispatchState') in {'SENDING', 'UNRESOLVED'} for row in rows)
    whole = bool(isinstance(failure, dict) and any(failure.get(k) for k in ('code', 'type', 'message')))
    whole = whole and not unknown and not rows
    members = {row['childInvocationId'] for row in rows
               if row.get('childInvocationId') and not row.get('runtimeTaskId')
               and row.get('dispatchState') == 'FAILED'
               and row.get('runtimeState') in {'FAILED', 'REJECTED'}}
    return whole, members


def explicit_scope_refusal(status, payload):
    # A not-found/forbidden response is an opaque refusal, given own-scope
    # positive controls. A 2xx stop acknowledgement alone is not a refusal.
    if status in {401, 403, 404}:
        return True
    if not (200 <= status < 300 or status == 400):
        return False
    return payload.get('allowed') is False or payload.get('denied') is True
