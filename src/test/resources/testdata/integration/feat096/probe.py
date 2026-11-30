"""External demo/Broker probe. Never treats unissued identity as permission success."""
import sys, json, time, uuid, os
from pathlib import Path

ILLEGAL_VARIANTS = {'emptyAgentId': [{'agentId': ''}],
                    'blankAgentId': [{'agentId': '   '}],
                    'missingAgentId': [{}]}


def input_rejection_checks(case, status, submitted, observed, events, before, after, rpc):
    failure = observed.get('failure') or {}
    rejected = ((status == 400 and submitted.get('type') == 'IllegalArgumentException')
                or failure.get('type') == 'IllegalArgumentException'
                or failure.get('code') == 'VALIDATION_FAILED')
    if case in {'inputDeploymentLimit', 'inputHardLimit'}:
        rejected |= failure.get('code') == 'OVERLOADED'
    return {
        'explicitProductValidation': rejected,
        'zeroRequests': not any(e['topic'].endswith('_req') for e in events),
        'zeroDelivery': not any(e['topic'].endswith('_deliver') for e in events),
        'zeroBusinessInvocations': bool(before) and set(before) == set(after) and all(
            before[k]['processId'] == after[k]['processId']
            and before[k]['invoked'] == after[k]['invoked']
            and before[k]['injectedFailures'] == after[k]['injectedFailures'] for k in before),
        'noReceiverOrRelayRpc': not rpc['relay'] and not rpc['callee'],
        'noCallerPermissionRpc': not any(e['path'].endswith('/invocations:check') for e in rpc['caller']),
    }


def run_probe(demo, case, output):
    sys.path.insert(0, str(demo / 'scripts'))
    import scenarios as s
    import verify as v
    from case_dispatch import dispatch
    if dispatch(s, v, case, output):
        return
    if case == 'approvalExpired':
        from approval_expiry import run
        run(s,v,output)
        return
    if case == 'authDeny':
        from permission_case import run
        run(s,v,case,output)
        return
    if case in {'inputDeploymentLimit', 'inputHardLimit'}:
        from limit_cases import run
        run(s, v, case, output)
        return
    if case == 'wireNoDowngrade':
        from approvals import run_no_downgrade
        run_no_downgrade(s, v, output)
        return
    if case == 'recoveryAuthPending':
        from auth_recovery import run
        run(s, v, output)
        return
    if case == 'bufferMatchAfterRestart':
        from buffer_match import run
        run(s, v, output)
        return
    if case == 'bufferWriteFailure':
        from auth_verdict_save import run
        run(s, v, output, buffer_case=True)
        return
    if case == 'ackAuthVerdictSave':
        from auth_verdict_save import run
        run(s, v, output)
        return
    if case in {'storeRedisAof', 'storeRedisRdb'}:
        from persistence_restart import run
        run(s, v, case, output)
        return
    if case == 'queryChild':
        from query_children import run
        run(s, v, output)
        return
    if case in {'registryNotReady', 'registryRegistrationFailure'}:
        from registration_gate import run
        run(s, v, case, output)
        return
    if case in {'storeDirectWrite', 'storeAuthWrite', 'storeDirectPendingWrite', 'storeAuthPendingWrite'}:
        from store_write import run
        run(s, v, case, output)
        return
    if case in {'directOutcomeMissing', 'directBatchOneMissing'}:
        from missing_identity import run_direct_missing
        run_direct_missing(s, v, case, output)
        return
    if case == 'stateInputRequired':
        from input_required import run
        run(s, v, output)
        raise SystemExit(0)
    if case == 'registryHealthLost':
        from health_lost import run
        run(s, v, output)
        raise SystemExit(0)
    if case == 'stopUnsent':
        from stop_unsent import run
        run(s, v, output)
        raise SystemExit(0)
    if case in {'streamCloseSibling', 'streamRdcFailureAfterStart', 'streamIndependent'}:
        from streams import run_close_sibling
        run_close_sibling(s, v, output, case)
        raise SystemExit(0)
    if case in {'streamInvalidRef', 'streamCrossTask'}:
        from streams import run_invalid_reference
        run_invalid_reference(s, v, output, case)
        raise SystemExit(0)
    if case == 'wireResponseCompatible':
        from responses import run_response_compatible
        run_response_compatible(s, v, output)
        raise SystemExit(0)
    if case == 'registryNoCandidates':
        from discovery import run
        run(s, v, output)
        raise SystemExit(0)
    if case in {'approvalRdcDownAfterAllow', 'approvalRelayRestart'}:
        from approved_execution import run
        run(s, v, output, case)
        raise SystemExit(0)
    from approvals import CASES as APPROVAL_CASES, run_approval
    if case in APPROVAL_CASES:
        run_approval(s, v, case, output)
        raise SystemExit(0)
    if case == 'authMissingVerdict':
        from verdicts import run_missing_verdict
        run_missing_verdict(s, v, output)
        raise SystemExit(0)
    if case == 'authDelayedVerdict':
        from verdicts import run_delayed
        run_delayed(s, v, output)
        raise SystemExit(0)
    from missing_identity import CASES as MISSING_CASES, run_missing
    if case in MISSING_CASES:
        run_missing(s, v, case, output)
        raise SystemExit(0)
    from faults import CASES as FAULT_CASES, run_fault
    if case in FAULT_CASES:
        run_fault(s, v, case, output)
        raise SystemExit(0)
    from states import CASES as STATE_CASES, run_state
    if case in STATE_CASES:
        run_state(s, v, case, output)
        raise SystemExit(0)
    from journey import CASES, run_journey
    if case in CASES:
        run_journey(s, v, case, output)
        raise SystemExit(0)

    if case == 'inputIllegal':
        from journey import save_safe
        evidence = {'case': case, 'passed': False, 'variants': []}
        try:
            for variant, targets in ILLEGAL_VARIANTS.items():
                # Preserve every completed variant in the existing unique evidence file.
                result = run_basic(s, v, case, targets)
                evidence['variants'].append({'variant': variant, **result})
                if not result['passed']:
                    break  # Avoid another send after an unexpected input-validation bypass.
            evidence['passed'] = (len(evidence['variants']) == len(ILLEGAL_VARIANTS)
                                  and all(item['passed'] for item in evidence['variants']))
        finally:
            save_safe(output, evidence, '')
        return
    result = run_basic(s, v, case)
    from journey import save_safe
    save_safe(output, result, '')


def run_basic(s, v, case, target_override=None):
    if case == 'inputHardLimit':
        import importlib.util
        spec = importlib.util.spec_from_file_location('demo_lifecycle', Path(s.__file__).with_name('run.py'))
        lifecycle = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(lifecycle)
        pid = lifecycle.owned('mainplan')
        environment = Path(f'/proc/{pid}/environ').read_bytes().split(b'\0')
        configured = b'BATCH_MAX_SIZE=64' in environment
        del environment
        if not configured:
            raise ValueError('Hard boundary requires mainplan BATCH_MAX_SIZE=64')
    v.IDENTITY_MODE = 'unissued'
    os.environ['FEAT096_EXPECTED_AUTHORIZATION'] = v.identity_headers()['x-origin-authorization']
    start = s.broker('checkpoint')
    before, rpc_before = v.execution_counts(), v.rdc_observations()
    targets = {'inputEmpty': [], 'inputIllegal': [{'agentId': ''}],
               'inputDeploymentLimit': [{'agentId': 'limit-' + str(i)} for i in range(17)],
               'inputHardLimit': [{'agentId': 'limit-' + str(i)} for i in range(65)],
               'inputDuplicate': [{'agentId': 'travel-trip'}] * 2,
               'wireToken': [{'agentId': name} for name in s.TARGETS]}[case]
    if target_override is not None:
        targets = target_override
    context = 'acceptance-' + str(uuid.uuid4())
    status, submitted = v.request('http://127.0.0.1:18191/demo/batches',
        {'targets': targets, 'input': v.INPUT, 'timeoutMillis': 10000, 'contextId': context}, v.identity_headers())
    observed = {}
    deadline = time.monotonic() + (20 if case == 'wireToken' else 12)
    while time.monotonic() < deadline:
        if status == 202:
            _, observed = v.request('http://127.0.0.1:18191' + submitted['observationUrl'])
            if case == 'wireToken' and observed.get('finished'):
                break
        time.sleep(.2)
    scan = s.broker('scan', checkpoint=start)
    if scan.get('complete') is not True:
        raise ValueError('Incomplete Broker observation; cannot assert zero requests')
    events = scan['events']
    # Isolated demo run: the entire fixed interval must have no requests for invalid inputs.
    requests = [e for e in events if e['topic'].endswith('_req')]
    after = v.execution_counts()
    unchanged = all(before[k]['processId'] == after[k]['processId'] and before[k]['invoked'] == after[k]['invoked']
                    and before[k]['injectedFailures'] == after[k]['injectedFailures'] for k in before)
    rpc = v.rdc_delta(rpc_before, v.rdc_observations())
    failure = observed.get('failure') or {}
    if case == 'wireToken':
        requests = [e for e in requests if e.get('parentInvocationId') == submitted.get('parentInvocationId')]
        unique = {e.get('messageId'): e for e in requests}
        passed = (status == 202 and len(unique) == 3
                  and len({e.get('correlationId') for e in unique.values() if e.get('correlationId')}) == 3
                  and len({e.get('childInvocationId') for e in unique.values() if e.get('childInvocationId')}) == 3
                  and {e.get('targetServiceId') for e in unique.values()} == set(s.TARGETS)
                  and all(e.get('phase') == 'AUTH' and e.get('authorizationPresent')
                          and e.get('authorizationMatchesExpected') is True
                          and e.get('authorizationAbsentFromPayload') is True for e in unique.values()))
    else:
        # Only the adapter's explicit projection of the product exception is acceptable;
        # an arbitrary HTTP 400 (e.g. request decoding failure) is not product validation.
        checks = input_rejection_checks(case, status, submitted, observed, events, before, after, rpc)
        passed = all(checks.values())
    evidence = {'case': case, 'passed': bool(passed), 'identityMode': 'unissued-transport-diagnostic-only',
                'httpStatus': status, 'failure': failure, 'submission': submitted, 'events': events,
                'requestCountPhysical': len(requests), 'zeroBusinessInvocations': unchanged, 'rdcCalls': rpc,
                'requirements': 'FEAT096 section4/A11 or A22; L2 3.1/4.7 token transport'}
    if case != 'wireToken':
        evidence['checks'] = checks
    return evidence


if __name__ == '__main__':
    demo, case, output = Path(sys.argv[1]), sys.argv[2], Path(sys.argv[3])
    # Polls and cleanup must have a chance to finish before the Java watchdog.
    os.environ['FEAT096_HTTP_TIMEOUT_SECONDS'] = '8'
    from journey import save_safe
    try:
        from acceptance_policy import blocked_result
        blocked = blocked_result(case)
        if blocked is not None:
            save_safe(output, blocked, '')
            raise SystemExit(0)
        grouped_root = os.environ.get('FEAT096_GROUP_RUN_ROOT')
        if grouped_root:
            import subprocess
            root = Path(grouped_root).resolve()
            subprocess.run([sys.executable, str(root / 'stabilize.py')],
                           stdout=subprocess.DEVNULL, check=True, timeout=250)
            refreshed = subprocess.run([sys.executable, str(root / 'refresh-env.py')],
                                       capture_output=True, text=True, check=True, timeout=40)
            os.environ.update(json.loads(refreshed.stdout))
            refreshed = None
        run_probe(demo, case, output)
    except Exception as error:
        evidence = {}
        if output.exists():
            try:
                evidence = json.loads(output.read_text(encoding='utf-8'))
            except (OSError, ValueError):
                pass
        evidence.update(case=case, passed=False, fixtureErrorType=type(error).__name__,
                        fixtureError='Fixture or precondition failed; raw exception suppressed')
        import traceback
        evidence['fixtureStackLocations']=[{'file':Path(frame.filename).name,
            'line':frame.lineno,'function':frame.name}
            for frame in traceback.extract_tb(error.__traceback__)]
        save_safe(output, evidence, os.environ.get('RDC_USER_AUTHORIZATION', ''))
        print('FEAT096 fixture error: ' + type(error).__name__)
        raise SystemExit(2)
