"""A13 production memory rejection against the real packaged Runtime; no business requests."""
import hashlib
from contextlib import contextmanager
import json
import os
from pathlib import Path
import re
import signal
import socket
import subprocess
import sys
import tempfile
import time
import uuid

from journey import save_safe


@contextmanager
def real_dependencies(demo, env, evidence, output):
    """Own an idle demo infrastructure lifecycle; never stop pre-existing services."""
    compose = ['docker', 'compose', '-f', str(demo / 'bus/compose.yml')]
    launcher = [sys.executable, str(demo / 'scripts/run.py')]
    roles = ['rdc', 'rdc-caller-observer']
    evidence['dependencyLifecycle'] = []

    def command(args, timeout):
        completed = subprocess.run(args, env=env, stdout=subprocess.PIPE,
                                   stderr=subprocess.STDOUT, timeout=timeout)
        # Launcher output is not the product Oracle. Retain exit status only;
        # failed setup is an ERROR and never a successful memory rejection.
        evidence['dependencyLifecycle'].append({'action': args[-2:], 'exitCode': completed.returncode})
        if completed.returncode:
            raise RuntimeError('Real dependency lifecycle command failed')
        return completed.stdout.decode('utf-8', errors='replace')

    existing = command(compose + ['ps', '-aq'], 15).strip()
    if existing:
        raise ValueError('Startup test needs exclusive idle demo infrastructure')
    # Use the launcher ownership checks before acquiring any process or container.
    import importlib.util
    spec = importlib.util.spec_from_file_location('feat096_lifecycle', demo / 'scripts/run.py')
    lifecycle = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(lifecycle)
    if any(lifecycle.owned(role) for role in lifecycle.ROLES):
        raise ValueError('Startup test will not replace a running demo process')
    for port in (15496, 16396, 19876, 20911, 18096, 18099, 18191):
        with socket.socket() as connection:
            connection.settimeout(.5)
            if connection.connect_ex(('127.0.0.1', port)) == 0:
                raise ValueError('Startup fixture port is already occupied')
    started_roles = []
    try:
        command(launcher + ['infra'], 220)
        for role in roles:
            started_roles.append(role)  # Includes a partially started process on failure.
            command(launcher + ['start', '--role', role], 115)
        evidence['dependenciesReady'] = True
        yield
    finally:
        errors = []
        for role in reversed(started_roles):
            try:
                command(launcher + ['stop', '--role', role], 40)
            except (RuntimeError, subprocess.TimeoutExpired):
                errors.append(role)
        try:
            command(compose + ['down'], 45)  # Preserve all existing named volume data.
        except (RuntimeError, subprocess.TimeoutExpired):
            errors.append('compose')
        evidence['dependencyCleanup'] = {'success': not errors, 'failed': errors}
        save_safe(output, evidence, os.environ.get('RDC_USER_AUTHORIZATION', ''))
        if errors:
            raise RuntimeError('Owned dependency cleanup failed')


def run(demo, output):
    jar = demo / 'agent-mainplan/target/travel-callbatch-mainplan-0.1.2.jar'
    repo = Path(os.environ.get('SUT_M2_REPO') or Path.home() / '.m2' / 'repository').expanduser().resolve()
    installed = repo / 'com/openjiuwen/example/travel-callbatch-mainplan/0.1.2/travel-callbatch-mainplan-0.1.2.jar'
    digest = lambda path: hashlib.sha256(path.read_bytes()).hexdigest()
    evidence = {'case': 'storeProductionMemory', 'passed': False,
                'profiles': ['bus', 'prod'], 'storeType': 'memory', 'businessRequests': 0}
    try:
        if not jar.is_file() or not installed.is_file() or digest(jar) != digest(installed):
            raise ValueError('Demo target and installed artifact must exist and match')
        evidence['artifactSha256'] = digest(jar)
        identifier = 'feat096-startup-' + str(uuid.uuid4())
        env = dict(os.environ, SUT_M2_REPO=str(repo), RUNTIME_SERVICE_ID=identifier, DEMO_STORE_TYPE='memory')
        # An older fixture database may contain manually initialized auth tables.
        # Use the demo-supported fresh database path; preserve all prior databases.
        env.setdefault('DEMO_RDC_DATABASE', 'feat096_startup_' + uuid.uuid4().hex[:12])
        # Match the existing local demo launcher configuration. This is the RDC
        # registration credential, never a user identity or an allow verdict.
        env.setdefault('RDC_REGISTRY_TOKEN', 'feat096-local-registry-token')
        with real_dependencies(demo, env, evidence, output), tempfile.TemporaryDirectory(prefix='feat096-startup-') as work:
            # Capture output in memory; no raw startup log with environment secrets is persisted.
            command = ['java', '-Xms128m', '-Xmx640m', '-XX:ActiveProcessorCount=4',
                       '-Dfeat096.demo.role=startup-check', '-jar', str(jar.resolve()),
                       '--spring.profiles.active=bus,prod', '--server.port=18191',
                       '--openjiuwen.service.bus.consumer.store.type=memory',
                       '--logging.file.name=', '--logging.file.path=']
            env['DEMO_LOG_DIR'] = work
            started = time.monotonic()
            process = subprocess.Popen(command, cwd=work, env=env, stdout=subprocess.PIPE,
                                       stderr=subprocess.STDOUT, start_new_session=True)
            timeout = False
            try:
                stdout, _ = process.communicate(timeout=65)
            except subprocess.TimeoutExpired:
                timeout = True
                os.killpg(process.pid, signal.SIGTERM)
                try:
                    stdout, _ = process.communicate(timeout=8)
                except subprocess.TimeoutExpired:
                    os.killpg(process.pid, signal.SIGKILL)
                    stdout, _ = process.communicate(timeout=5)
            finally:
                if process.poll() is None:
                    os.killpg(process.pid, signal.SIGKILL)
                    process.wait(timeout=5)
            log = stdout.decode('utf-8', errors='replace')
            # Match the documented semantic requirement, not a guessed exception type.
            guard_lines = [line for line in log.splitlines() if
                           re.search(r'(prod(uction)?|生产)', line, re.I)
                           and re.search(r'(memory|内存)', line, re.I)
                           and re.search(r'(must|require|not\s+allow|forbid|reject|unsupported|禁止|必须|不允许)', line, re.I)]
            ready = bool(re.search(r'Started TravelMainplanApplication\b', log))
            failed = process.returncode != 0 and not timeout
            checks = {'explicitProductionMemoryGuard': bool(guard_lines),
                      'exitedWithFailure': failed, 'neverReady': not ready}
            evidence.update(checks=checks, passed=all(checks.values()), exitCode=process.returncode,
                            elapsedSeconds=round(time.monotonic()-started, 3), watchdogExpired=timeout,
                            startupLog=log, guardLines=guard_lines)
            save_safe(output, evidence, os.environ.get('RDC_USER_AUTHORIZATION', ''))
            if not ready and not guard_lines:
                raise ValueError('Startup did not reach a verifiable production-memory gate; inspect sanitized log')
    except Exception as error:
        evidence.update(passed=False, fixtureErrorType=type(error).__name__,
                        fixtureError='Startup precondition/observation failed')
        save_safe(output, evidence, os.environ.get('RDC_USER_AUTHORIZATION', ''))
        raise


if __name__ == '__main__':
    try:
        run(Path(sys.argv[1]), Path(sys.argv[2]))
    except Exception as error:
        print('FEAT096 startup fixture error: ' + type(error).__name__)
        raise SystemExit(2)
