"""Real Broker negative protocol injection and approval scope checks."""
import json
import os
import time
import uuid
from case_runtime import Case, require, no_invoke, wait_for, unique_requests
from verdicts import actual_allow

CASES = {'wireMissingMode', 'wireUnknownMode', 'wireConflictingMode', 'wireDirectMany',
         'approvalWrongSubject', 'approvalWrongTenant', 'approvalWrongCaller', 'inputMixedMode'}


def inject(c, target, parent, child, phase, changes=None):
    route = c.s.route(target)
    identifier = 'protocol-' + uuid.uuid4().hex
    tenant = os.environ.get('AGENT_BUS_TENANT', 'feat096')
    payload = {'jsonrpc': '2.0', 'id': identifier, 'method': 'SendMessage', 'params': {
        'tenant': tenant, 'metadata': {'parentInvocationId': parent, 'childInvocationId': child},
        'message': {'messageId': identifier, 'contextId': c.id, 'role': 'ROLE_USER',
                    'parts': [{'text': c.v.INPUT}]}}}
    if phase == 'AUTH':
        payload['method'] = 'CheckInvocationAuthorization'
        payload['params'].pop('message')
    props = {'tenantId': tenant, 'messageId': identifier, 'correlationId': identifier,
             'traceId': uuid.uuid5(uuid.NAMESPACE_URL, parent).hex,
             'sourceServiceId': 'travel-mainplan', 'originalCaller': 'travel-mainplan',
             'targetServiceId': route['serviceId'], 'routeHandle': route['routeHandle'],
             'eventType': 'A2A_CALL_AUTH_REQUEST' if phase == 'AUTH' else 'A2A_CALL_REQUESTED', 'capability': 'a2a',
             'deadlineMillisEpoch': str(int(time.time()*1000) + 60000),
             'authorization': c.token, 'userId': c.headers['x-user-id'],
             'idempotencyKey': identifier, 'inlinePayload': json.dumps(payload)}
    if phase is not None:
        props['phase'] = phase
    props.update(changes or {})
    return c.s.broker('inject', properties=props, **({'queueId':c.inject_queue}
        if hasattr(c,'inject_queue') else {}))['messageId']


def approve(c, target, parent, child):
    sent = inject(c, target, parent, child, 'AUTH')
    events = wait_for(c.scan, lambda rows: any(e.get('correlationId') == sent
        and e.get('eventType') == 'A2A_AUTH_VERDICT' for e in rows), 25)
    verdicts = [e for e in events if e.get('correlationId') == sent
                and e.get('eventType') == 'A2A_AUTH_VERDICT']
    permission = [e for e in c.calls()['relay'] if sent in e.get('correlation', {}).values()]
    require(verdicts and all(e.get('allowed') is True for e in verdicts)
            and len(permission) == 1 and actual_allow(permission[0], target),
            'Real approved scope prerequisite unavailable')
    return sent


def run(s, v, name, output):
    if name=='inputMixedMode':
        from mixed_input import run as mixed
        return mixed(s,v,name,output)
    if name in {'wireDirectMany','wireConflictingMode'}:
        from fixed_mode import run as fixed
        return fixed(s,v,name,output)
    # Use an actually allowed identity so an unrelated identity rejection cannot
    # hide a mode-validation bypass or manufacture a zero-business result.
    with Case(s, v, name, output) as c:
        c.baseline()
        if name == 'inputMixedMode':
            # Bind only the public adapter's request encoding, never an expected result.
            c.binding.need('submitMixedMode')
            response = c.binding.call('submitMixedMode', runId=c.id, targets=c.targets,
                                      input=v.INPUT, userId=c.headers['x-user-id'])
            c.evidence['response'] = response
            c.check('productRejectsMixedInput', response.get('code') == 'VALIDATION_FAILED'
                    and response.get('source') == 'PRODUCT_EXCEPTION')
            events = c.scan()
            c.check('noDispatch', not unique_requests(events)
                    and not any(e['topic'].endswith('_deliver') for e in events))
            c.check('noBusiness', no_invoke(c.before, v.execution_counts()))
            c.finish()
            return
        parent, child = c.id + '-parent', c.id + '-child'
        target = c.targets[0]
        changes = {}
        approval = name.startswith('approval')
        if approval or name == 'wireConflictingMode':
            changes['correlationId'] = approve(c, target, parent, child)
        if name == 'approvalWrongSubject':
            # Feature A20 explicitly prohibits cross-subject reuse; testing this
            # external invariant does not assume the internal approval key shape.
            from identity_controls import secondary_identity
            uid,token=secondary_identity(c)
            changes.update(userId=uid,authorization=token)
        elif name == 'approvalWrongTenant':
            changes['tenantId'] = os.environ.get('AGENT_BUS_TENANT','feat096')+'-foreign'
            require(changes['tenantId'] != os.environ.get('AGENT_BUS_TENANT','feat096'),
                    'Foreign tenant must differ from original approval tenant')
            # Main Relay is tenant-filtered: a foreign request needs an actual
            # foreign-tenant consumer before its approval rejection is testable.
            from contextlib import ExitStack
            from foreign_relay import relay
            stack=ExitStack();c.restorers.append(stack.close)
            foreign_log=stack.enter_context(relay(c,changes['tenantId']))
        elif name == 'approvalWrongCaller':
            changes.update(sourceServiceId='travel-hotel', originalCaller='travel-hotel')
        if name in {'wireDirectMany', 'wireConflictingMode'}:
            # Use the frozen wire binding delivered with the product, not guessed N fields.
            changes.update(c.binding.value('multiTargetEnvelope'))
        phase = None if name == 'wireMissingMode' else 'UNKNOWN_TEST_MODE' if name == 'wireUnknownMode' else (
            'DIRECT' if name in {'wireDirectMany', 'wireConflictingMode'} else 'EXEC')
        checkpoint = s.broker('checkpoint')
        rpc_before = v.rdc_observations()
        sent = inject(c, target, parent, child, phase, changes)
        correlation = changes.get('correlationId', sent)
        def read():
            scan = s.broker('scan', checkpoint=checkpoint)
            require(scan.get('complete') is True, 'Incomplete protocol interval')
            return scan['events']
        events = wait_for(read, lambda rows: any(e.get('correlationId') == correlation
            and e.get('allowed') is False for e in rows), 20)
        verdicts = [e for e in events if e.get('correlationId') == correlation and e.get('allowed') is False]
        calls = v.rdc_delta(rpc_before, v.rdc_observations())
        c.evidence.update(injectedMessageId=sent, injectedPhase=phase, events=events, rdcCalls=calls)
        if name=='approvalWrongTenant':
            consumed=bool(verdicts) or sent in foreign_log.read_text(errors='replace')
            c.evidence['foreignRelayConsumedOriginalRequest']=consumed
            require(consumed,'Foreign tenant Relay must actually consume original request')
        # A generic VALIDATION_FAILED caused by route-service authentication
        # cannot prove phase validation. Preserve evidence, report prerequisite.
        if name in {'wireMissingMode', 'wireUnknownMode'}:
            require(not any(e.get('path') == '/v2/route-handle:resolve'
                            and e.get('httpStatus') != 200 for e in calls['relay']),
                    'Route resolution failed before phase validation; rejection is inconclusive')
        c.check('explicitProtocolRejection', bool(verdicts) and all(
            e.get('code') in {'NO_APPROVAL','TENANT_MISMATCH','TENANT_INVALID','VALIDATION_FAILED','ROUTE_NOT_FOUND'}
            if name=='approvalWrongTenant' else e.get('code') == 'NO_APPROVAL' if approval else True
            for e in verdicts))
        c.check('zeroDelivery', not any(e['topic'].endswith('_deliver') for e in events))
        c.check('zeroInvoke', no_invoke(c.before, v.execution_counts()))
        c.check('noDowngradeOrExtraRequest', {e.get('messageId') for e in unique_requests(events)} == {sent})
        # FEAT requires rejection and zero delivery for invalid modes; it does
        # not prescribe whether validation precedes a permission RPC.
        c.finish()
