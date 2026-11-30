"""Owned full-topology setup/teardown for exact WSL FEAT096 test runs.

Invoke start before the existing Skill run-wsl-tests runner, stop in its finally.
No acceptance tests are executed here. Secrets stay in the inherited environment.
"""
import argparse
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import socket
import subprocess
import sys
import uuid

from journey import save_safe


def process_environment(pid):
    """Runtime-only copy. Callers must clear it and never include it in evidence."""
    return dict(item.decode().split('=', 1) for item in
                Path(f'/proc/{pid}/environ').read_bytes().split(b'\0') if b'=' in item)


def verify_owned_environment(environment, evidence, output):
    return (environment.get('FEAT096_STACK_OWNER') == evidence.get('owner')
            and bool(evidence.get('owner'))
            and environment.get('FEAT096_STACK_MANIFEST') == str(output.resolve()))


def save_ownership(output, evidence):
    temporary = output.with_name(output.name + '.ownership-tmp')
    save_safe(temporary, evidence, '')
    os.replace(temporary, output)


def reconcile_restart(driver, role, pid, evidence, output):
    """Adopt only a replacement explicitly launched by this stack's restart."""
    current = driver.owned(role)
    pending = evidence.get('pendingRestarts', {}).get(role)
    if current and current != pid:
        if not pending or pending.get('oldPid') != pid:
            raise ValueError('Role changed without an owned restart')
        environment = process_environment(current)
        try:
            if (not verify_owned_environment(environment, evidence, output)
                    or environment.get('FEAT096_RESTART_ID') != pending.get('id')):
                raise ValueError('Replacement process ownership mismatch')
        finally:
            environment.clear()
        evidence['roles'][role] = current
        evidence.setdefault('restarts', []).append({
            'role': role, 'oldPid': pid, 'newPid': current, 'id': pending['id']})
        evidence['pendingRestarts'].pop(role)
        save_ownership(output, evidence)
    return current


def lifecycle(demo):
    spec = importlib.util.spec_from_file_location('feat096_owned_stack', demo / 'scripts/run.py')
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def validate_artifacts(demo, repo):
    rows = []
    for module in ('mainplan', 'trip', 'hotel', 'test-driver'):
        name = 'travel-callbatch-' + module
        directory = module if module == 'test-driver' else 'agent-' + module
        built = demo / f'{directory}/target/{name}-0.1.2.jar'
        installed = repo / f'com/openjiuwen/example/{name}/0.1.2/{name}-0.1.2.jar'
        digest = lambda p: hashlib.sha256(p.read_bytes()).hexdigest()
        built_hash, installed_hash = digest(built), digest(installed)
        if built_hash != installed_hash:
            raise ValueError('Demo installed and target JAR differ: ' + module)
        rows.append({'artifact': name, 'sha256': built_hash})
    return rows


def operate(action, demo, output):
    if action == 'start' and output.exists():
        raise ValueError('Use a new evidence path; do not overwrite previous ownership')
    driver = lifecycle(demo)
    compose = ['docker', 'compose', '-f', str(demo / 'bus/compose.yml')]
    launch = [sys.executable, str(demo / 'scripts/run.py')]
    env = dict(os.environ)
    repo = Path(env.get('SUT_M2_REPO') or Path.home() / '.m2' / 'repository').expanduser().resolve()
    env['SUT_M2_REPO'] = str(repo)
    env.setdefault('RDC_REGISTRY_TOKEN', 'feat096-local-registry-token')
    evidence = ({'fixture': 'FEAT096_FULL_STACK', 'owner': str(uuid.uuid4()),
                 'demo': str(demo), 'state': 'preflight', 'roles': {}, 'actions': []}
                if action == 'start' else json.loads(output.read_text(encoding='utf-8')))
    env.update(FEAT096_STACK_OWNER=evidence['owner'], FEAT096_STACK_MANIFEST=str(output.resolve()))

    def command(args, timeout, check=True):
        result = subprocess.run(args, env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                timeout=timeout, text=True, encoding='utf-8', errors='replace')
        evidence['actions'].append({'action': args[-2:], 'exitCode': result.returncode})
        if check and result.returncode:
            raise RuntimeError('Full topology lifecycle command failed')
        return result.stdout

    def cleanup():
        errors = []
        for role, pid in reversed(list(evidence['roles'].items())):
            try:
                current = reconcile_restart(driver, role, pid, evidence, output)
                if current and current != pid:
                    # reconcile_restart proved the exact pending restart token.
                    pid = evidence['roles'][role]
                if current:
                    command(launch + ['stop', '--role', role], 40)
            except (OSError, ValueError, RuntimeError, subprocess.TimeoutExpired):
                errors.append(role)
        # Do not remove infrastructure underneath a process we could not stop.
        if evidence.get('infrastructureAcquired') and not errors:
            try:
                command(compose + ['down'], 45)
            except (OSError, RuntimeError, subprocess.TimeoutExpired):
                errors.append('compose')
        evidence.update(state='cleanup-failed' if errors else 'stopped', cleanupErrors=errors)
        if errors:
            raise RuntimeError('Owned full topology cleanup incomplete')

    try:
        if action == 'stop':
            if evidence.get('fixture') != 'FEAT096_FULL_STACK' or evidence.get('demo') != str(demo):
                raise ValueError('Full topology ownership evidence mismatch')
            cleanup()
            return
        evidence['configurationPresent'] = {
            key: bool(env.get(key, '').strip())
            for key in ('LLM_API_KEY', 'LLM_API_BASE', 'LLM_MODEL')}
        evidence['demoArtifacts'] = validate_artifacts(demo, repo)
        if any(driver.owned(role) for role in driver.ROLES) or command(compose + ['ps', '-aq'], 15).strip():
            raise ValueError('Full topology setup requires idle demo processes and Compose')
        for port in set(driver.PORTS.values()) | {15496, 16396, 19876, 20911}:
            with socket.socket() as sock:
                sock.settimeout(.5)
                if sock.connect_ex(('127.0.0.1', port)) == 0:
                    raise ValueError('A required fixture port is occupied')
        evidence['infrastructureAcquired'] = True
        try:
            command(launch + ['infra'], 220)
            for role in driver.ROLES:
                try:
                    command(launch + ['start', '--role', role], 115)
                finally:
                    pid = driver.owned(role)
                    if pid:
                        evidence['roles'][role] = pid
                    save_safe(output, evidence, env.get('RDC_USER_AUTHORIZATION', ''))
                if not pid or not driver.ready(role):
                    raise ValueError('Started role did not pass readiness')
            evidence.update(state='ready', readyRoles=list(evidence['roles']))
        except Exception:
            cleanup()
            raise
    except Exception as error:
        evidence.update(fixtureErrorType=type(error).__name__,
                        fixtureError='Full topology setup/cleanup prerequisite failed')
        if evidence.get('state') == 'preflight':
            evidence['state'] = 'preflight-failed'
        raise
    finally:
        save_safe(output, evidence, env.get('RDC_USER_AUTHORIZATION', ''))


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action', choices=('start', 'stop'))
    parser.add_argument('demo', type=Path)
    parser.add_argument('output', type=Path)
    parser.add_argument('--read-llm-key', action='store_true')
    args = parser.parse_args()
    try:
        if args.read_llm_key:
            os.environ['LLM_API_KEY'] = sys.stdin.readline().strip()
            if not os.environ['LLM_API_KEY']:
                raise ValueError('Empty LLM key on stdin')
        operate(args.action, args.demo.resolve(), args.output.resolve())
    except Exception as error:
        print('FEAT096 full topology prerequisite: ' + type(error).__name__)
        raise SystemExit(2)
