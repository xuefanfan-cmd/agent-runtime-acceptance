"""Explicit executable case registry; unknown names never fall through as PASS."""
import importlib

MODULES = ('direct_cases', 'protocol_cases', 'authorization_cases', 'recovery_cases',
           'storage_cases', 'flow_cases', 'stream_cases')


def registry():
    result = {}
    for name in MODULES:
        module = importlib.import_module(name)
        for case in module.CASES:
            if case in result:
                raise ValueError('Duplicate FEAT096 case dispatch: ' + case)
            result[case] = module.run
    return result


def dispatch(s, v, case, output):
    implementation = registry().get(case)
    if implementation is None:
        return False
    implementation(s, v, case, output)
    return True
