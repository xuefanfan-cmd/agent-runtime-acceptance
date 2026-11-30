"""Scope the documented size configuration to one boundary case and restore it."""
from full_stack import process_environment
from owned_restart import restart
from journey import save_safe


def run(s, v, name, output):
    from probe import run_basic
    driver, demo = s.lifecycle_driver, s.ROOT
    env = process_environment(driver.owned('mainplan'))
    try:
        original = int(env.get('BATCH_MAX_SIZE', '16'))
    finally:
        env.clear()
    if original not in {16, 64}:
        raise ValueError('Boundary fixture only restores documented 16/64 deployments')
    requested = 64 if name == 'inputHardLimit' else 16
    evidence = {'case': name, 'passed': False, 'transitions': []}
    try:
        if original != requested:
            restart(driver, demo, 'mainplan', driver.owned('mainplan'), evidence['transitions'],
                    batch_max_size=requested)
        evidence.update(run_basic(s, v, name))
    finally:
        try:
            if original != requested:
                restart(driver, demo, 'mainplan', driver.owned('mainplan'), evidence['transitions'],
                        batch_max_size=original)
            evidence['configurationRestored'] = True
        except Exception:
            evidence.update(passed=False, configurationRestored=False)
            raise
        finally:
            save_safe(output, evidence, '')
