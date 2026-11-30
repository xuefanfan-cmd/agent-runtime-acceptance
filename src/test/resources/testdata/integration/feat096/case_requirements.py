"""Explicit unresolved adapters/contracts, separate from design and execution results.

An operation name is a dependency, not an implementation. No endpoint defaults
are invented for contracts that have not been delivered. This inventory is used
by offline preflight to report every missing item before starting infrastructure.
"""
from direct_cases import CASES as DIRECT
from recovery_cases import CASES as RECOVERY

REQUIREMENTS = {}


def add(cases, *dependencies):
    for case in cases:
        REQUIREMENTS.setdefault(case, set()).update(dependencies)


add([c for c in DIRECT if c.startswith('directOutcome') and not c.endswith('Allow')]
    + ['directOutcomeMissing'], 'contract:querySingle')
add(['authValidationError'], 'fixture:invalidAuthorizationInput')
add(['authBypassed'], 'contract:authorizationBypassed')
add(['inputMixedMode'], 'contract:submitMixedMode')
add(['wireDirectMany','wireConflictingMode'], 'contract:multiTargetEnvelope')
add(['approvalWrongTenant'], 'contract:approvalTenantScope', 'fixture:secondaryTenantInjection')
add(['approvalWrongCaller'], 'contract:approvalScopeBinding')
add(['approvalRelaySwitch'], 'fixture:relaySwitch')
add(['dispatchPermanent'], 'fixture:permanentSendFailure')
add(['tokenExpireBeforeDirect','tokenExpireBeforeExec'], 'fixture:preSubmitIdentityExpiryGate')
add(['queryCrossScope'], 'contract:queryOtherScope', 'contract:submitOtherScope')
add(['stopCrossScope'], 'contract:queryOtherScope', 'contract:submitOtherScope', 'contract:stopOtherScope')
add(['wireNestedToken'], 'fixture:submitNested')
add(['stateNoSuccess'], 'fixture:businessTerminalStates')
add(['capacityCalleeLanes'], 'fixture:submitCalleeLane', 'config:calleeLaneQuota')
add(['bufferTtlDeadLetter','bufferDeadLetterFailure'], 'fixture:pendingRead',
    'contract:deadLetters', 'fixture:deadLetterAckHistory', 'config:pendingResponseTtlSeconds')
add(['bufferDeadLetterFailure'], 'fixture:deadLetterWrite')
add(['tokenTerminalCleanup','tokenUnresolvedRetention'], 'contract:credentialRetention',
    'config:credentialRetentionSeconds')
add(['tokenNoLeak'], 'fixture:sensitiveOutputCounters')
add(['streamExpiredRef'], 'contract:streamExpiry')
add(['streamOverQuota'], 'config:streamSubscriptionLimit')
add(['streamCrossTenant'], 'config:otherTenant', 'fixture:secondTenantPositiveControl')

# Implemented topology and identity prerequisites are not missing adapters.
# They remain environmental prerequisites and are deliberately not counted as
# verified simply because Java/Python compilation succeeds.
ENVIRONMENT = {
    'authIdentityDependency': ['owned Keycloak manifest'],
    'authAuditFailure': ['owned isolated RDC database'],
    'calleeVerifyFailure': ['owned Keycloak admin session','callee verification reached'],
    'calleeAuditFailure': ['owned isolated RDC database','callee verification reached'],
    'tokenDeadlineBudget': ['issuer-issued short-lived token client'],
    'inputMax64': ['6 GiB free WSL memory for 61 extra Runtime contexts across 8 JVMs','RDC_ADMIN_AUTHORIZATION','64 actual permits'],
    'flowSingleReplica': ['one extra real travel JVM'],
    'directBatchOneDeny': ['RDC_ADMIN_AUTHORIZATION'],
    'authDeny': ['RDC_ADMIN_AUTHORIZATION'],
    'authRevokeNextBatch': ['RDC_ADMIN_AUTHORIZATION'],
    'directRevokeNextRequest': ['RDC_ADMIN_AUTHORIZATION'],
    'approvalRevokeAfterAllow': ['RDC_ADMIN_AUTHORIZATION'],
}

# Concrete adapters now exist. This is implementation inventory, not PASS evidence.
IMPLEMENTED_ADAPTERS = {
 'authValidationError':'validation_failure.py real RDC 400',
 'authBypassed':'bypassed_case.py actual RDC switch and response',
 'wireDirectMany':'fixed_mode.py original N=3 persisted children',
 'wireConflictingMode':'fixed_mode.py original N=3 persisted children',
 'approvalWrongTenant':'protocol_cases.py bounded foreign tenant injection',
 'approvalWrongCaller':'protocol_cases.py actual caller metadata mutation',
 'approvalRelaySwitch':'relay_switch.py second product Relay with shared Redis',
 'dispatchPermanent':'permanent_send.py actual Broker topic permission',
 'tokenExpireBeforeDirect':'token_expiry_gate.py original pre-SDK gate',
 'tokenExpireBeforeExec':'token_expiry_gate.py original pre-SDK gate',
 'queryCrossScope':'extra_caller.py independent caller Runtime',
 'stopCrossScope':'extra_caller.py independent caller Runtime',
 'wireNestedToken':'nested_call.py real inbound AgentHandler subcalls',
 'stateNoSuccess':'no_success.py actual business failure/cancel and capacity rejection',
 'capacityCalleeLanes':'callee_capacity.py actual product PAYLOAD/BRIDGE/PROJECTION guards',
 'tokenNoLeak':'token_outputs.py transparent model/audit observation',
 'streamExpiredRef':'stream_cases.py actual product reference expiry',
 'streamCrossTenant':'stream_cases.py only protocol tenant changed with live positive control',
}
for method in IMPLEMENTED_ADAPTERS:
    REQUIREMENTS.pop(method,None)
# The expiry/ACK scenarios have concrete triggers, but the durable dead-letter
# contract remains a product delivery question. Keep it explicit.
for method in ('bufferTtlDeadLetter','bufferDeadLetterFailure'):
    REQUIREMENTS[method]={'contract:durableDeadLetterAssociation'}
