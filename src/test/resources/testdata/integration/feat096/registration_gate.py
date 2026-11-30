"""Pause/drop actual registration transport for one isolated demo caller process."""
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import os
from pathlib import Path
import signal
import re
import socket
import subprocess
import tempfile
import threading
import time
import urllib.error
import urllib.request
import uuid

from full_stack import lifecycle, process_environment
from journey import save_safe


def run(s, v, case, output):
    demo = Path(s.__file__).resolve().parents[1]
    env = process_environment(lifecycle(demo).owned('mainplan'))
    identifier = 'registration-' + uuid.uuid4().hex
    arrived, release = threading.Event(), threading.Event()
    calls = []

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass

        def forward(self):
            body = self.rfile.read(int(self.headers.get('Content-Length', '0')))
            if self.command == 'POST' and self.path.endswith('/instances'):
                calls.append({'method': self.command, 'path': self.path})
                arrived.set()
                release.wait(70)
                self.close_connection = True
                self.connection.shutdown(socket.SHUT_RDWR)
                return
            headers = {k: value for k, value in self.headers.items()
                       if k.lower() not in {'host', 'content-length', 'connection'}}
            req = urllib.request.Request('http://127.0.0.1:18096' + self.path,
                data=body if body else None, headers=headers, method=self.command)
            try:
                response = urllib.request.urlopen(req, timeout=8)
            except urllib.error.HTTPError as error:
                response = error
            with response:
                data = response.read()
                self.send_response(response.status)
                self.send_header('Content-Type', 'application/json')
                self.send_header('Content-Length', str(len(data)))
                self.end_headers()
                self.wfile.write(data)

        do_GET = do_POST = do_DELETE = forward

    server = ThreadingHTTPServer(('127.0.0.1', 0), Handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    port = 18391
    with socket.socket() as sock:
        if sock.connect_ex(('127.0.0.1', port)) == 0:
            server.shutdown()
            raise ValueError('Isolated caller port occupied')
    evidence = {'case': case, 'passed': False, 'serviceId': identifier}
    process = None
    try:
        v.IDENTITY_MODE = 'unissued'
        checkpoint, before = s.broker('checkpoint'), v.execution_counts()
        env.update(RUNTIME_SERVICE_ID=identifier,
                   RDC_CALLER_BASE_URL='http://127.0.0.1:' + str(server.server_port))
        jar = demo / 'agent-mainplan/target/travel-callbatch-mainplan-0.1.2.jar'
        with tempfile.TemporaryDirectory(prefix='feat096-registration-') as temp:
            env['DEMO_LOG_DIR'] = temp
            with tempfile.TemporaryFile() as log:
                process = subprocess.Popen(['java', '-Xms128m', '-Xmx640m', '-XX:ActiveProcessorCount=4',
                    '-Dfeat096.demo.role=' + identifier, '-jar', str(jar), '--spring.profiles.active=bus',
                    '--server.port=' + str(port)], cwd=temp, env=env, stdout=log,
                    stderr=subprocess.STDOUT, start_new_session=True)
                env.clear()
                deadline = time.monotonic() + 60
                while not arrived.wait(.2) and process.poll() is None and time.monotonic() < deadline:
                    pass
                if not arrived.is_set():
                    log.seek(0)
                    startup = log.read().decode(errors='replace')
                    # Only fixed diagnostic classifications; never retain arbitrary log text.
                    evidence['startupDiagnosis'] = {
                        'exitCode': process.poll(),
                        'portInUse': 'already in use' in startup,
                        'missingClass': 'ClassNotFoundException' in startup or 'NoClassDefFoundError' in startup,
                        'zipError': 'ZipException' in startup or 'zip END header' in startup,
                        'noMainManifest': 'no main manifest' in startup,
                        'invalidJar': 'Invalid or corrupt jarfile' in startup,
                        'brokerGroupCollision': 'GROUP_NAME_DUPLICATE' in startup or 'already been created' in startup,
                        'applicationFailure': 'APPLICATION FAILED TO START' in startup,
                        'exceptionTypes': sorted(set(re.findall(r'\b(?:[a-zA-Z_][\w]*\.)+[A-Za-z_][\w]*(?:Exception|Error)\b', startup))),
                        'failedBeanNames': re.findall(r"Error creating bean with name '([A-Za-z0-9_.-]+)'", startup),
                    }
                    raise ValueError('Actual registration barrier not reached')
                evidence['registrationRequests'] = calls
                base = 'http://127.0.0.1:' + str(port)
                hstatus, health = v.request(base + '/health')
                evidence.update(healthStatus=hstatus, health=health)
                status, submitted = v.request(base + '/demo/batches', {
                    'targets': [{'agentId': t} for t in s.TARGETS], 'input': v.INPUT,
                    'contextId': identifier, 'timeoutMillis': 10000}, v.identity_headers())
                observation = {}
                if status == 202:
                    _, observation = v.request(base + submitted['observationUrl'])
                evidence.update(httpStatus=status, submission=submitted, observation=observation)
                checks = {
                    'actualRegistrationBlocked': bool(calls),
                    'notReady': health.get('agent_loaded') is False,
                    'explicitProductRejection': observation.get('finished') is True
                        and (observation.get('failure') or {}).get('type') == 'IllegalStateException'
                        and (observation.get('failure') or {}).get('code') == 'RUNTIME_NOT_READY'
                        and observation.get('result') is None,
                }
                if case == 'registryRegistrationFailure':
                    release.set()
                    try:
                        process.wait(timeout=20)
                    except subprocess.TimeoutExpired:
                        pass
                    evidence['exitCodeAfterRegistrationFailure'] = process.poll()
                    if process.poll() is None:
                        _, failed_health = v.request(base + '/health')
                        checks['neverReadyAfterFailedRegistration'] = failed_health.get('agent_loaded') is False
                        status2, submission2 = v.request(base + '/demo/batches', {
                            'targets': [{'agentId': t} for t in s.TARGETS], 'input': v.INPUT,
                            'contextId': identifier + '-after-failure', 'timeoutMillis': 10000}, v.identity_headers())
                        observed2 = {}
                        if status2 == 202:
                            _, observed2 = v.request(base + submission2['observationUrl'])
                        evidence['afterRegistrationFailure'] = observed2
                        checks['rejectedAfterRegistrationFailure'] = (observed2.get('failure') or {}).get('code') == 'RUNTIME_NOT_READY'
                    else:
                        checks['neverReadyAfterFailedRegistration'] = process.returncode != 0
                scan = s.broker('scan', checkpoint=checkpoint)
                if scan.get('complete') is not True:
                    raise ValueError('Broker observation incomplete')
                after = v.execution_counts()
                checks['zeroRequests'] = not any(e['topic'].endswith(('_req', '_deliver')) for e in scan['events'])
                checks['zeroInvoke'] = all(before[t]['processId'] == after[t]['processId'] and
                    before[t]['invoked'] == after[t]['invoked'] for t in before)
                evidence.update(checks=checks, passed=all(checks.values()), events=scan['events'])
                release.set()
                if process.poll() is None:
                    os.killpg(process.pid, signal.SIGTERM)
                    try:
                        process.wait(timeout=12)
                    except subprocess.TimeoutExpired:
                        os.killpg(process.pid, signal.SIGKILL)
                        process.wait(timeout=5)
                log.seek(0)
                text = log.read().decode(errors='replace')
                evidence['registrationFailureObserved'] = 'registration' in text.lower() and (
                    'RegistryV2ApiException' in text or 'registration failed' in text.lower())
                if case == 'registryRegistrationFailure' and not evidence['registrationFailureObserved']:
                    evidence['passed'] = False
    finally:
        env.clear()
        release.set()
        if process and process.poll() is None:
            os.killpg(process.pid, signal.SIGKILL)
            process.wait(timeout=5)
        server.shutdown()
        server.server_close()
        evidence['ownedProcessStopped'] = process is None or process.poll() is not None
        save_safe(output, evidence, '')
