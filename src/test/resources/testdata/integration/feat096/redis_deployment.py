"""FEAT096 A13: externally inspect real Redis deployment persistence settings.

This is a deployment qualification check, not a Runtime startup-guard test or
proof of task recovery. Only an isolated, labelled Redis container is changed.
"""
import json
import os
from pathlib import Path
import subprocess
import sys
import time
import uuid

from journey import save_safe


def persistence_eligibility(config):
    if set(config) != {'appendonly', 'appendfsync', 'save'}:
        raise ValueError('Redis persistence observation is incomplete')
    if config['appendonly'] not in {'yes', 'no'}:
        raise ValueError('Unknown Redis appendonly value')
    schedule = config['save'].split()
    if len(schedule) % 2 or any(not part.isdecimal() for part in schedule):
        raise ValueError('Invalid Redis snapshot schedule')
    rdb = bool(schedule) and all(int(schedule[i]) > 0 and int(schedule[i + 1]) > 0
                                for i in range(0, len(schedule), 2))
    aof = config['appendonly'] == 'yes' and config['appendfsync'] in {'everysec', 'always'}
    return {'eligible': aof or rdb, 'aofQualifies': aof, 'rdbQualifies': rdb,
            'reason': 'PERSISTENCE_CONFIGURED' if aof or rdb else 'PERSISTENCE_REQUIREMENT_NOT_MET'}


def run(output):
    owner = str(uuid.uuid4())
    name = 'feat096-redis-deployment-' + owner
    label = 'feat096.acceptance.owner'
    evidence = {'case': 'storeRedisVolatile', 'passed': False,
                'scope': 'DEPLOYMENT_CONFIGURATION_ONLY_NOT_RUNTIME_GUARD_OR_RECOVERY',
                'containerName': name, 'services': ['isolated-real-redis'], 'businessRequests': 0}
    created = False

    def docker(args, timeout=20, check=True):
        completed = subprocess.run(['docker', *args], stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                                   timeout=timeout, text=True, encoding='utf-8')
        if check and completed.returncode:
            raise RuntimeError('Isolated Redis Docker operation failed')
        return completed

    def cli(*args):
        return docker(['exec', name, 'redis-cli', '--json', *args]).stdout.strip()

    def config():
        values = {}
        for key in ('appendonly', 'appendfsync', 'save'):
            observed = json.loads(cli('CONFIG', 'GET', key))
            if not isinstance(observed, dict) or set(observed) != {key}:
                raise ValueError('Redis CONFIG GET did not return exactly the requested key')
            values[key] = observed[key]
        return values

    try:
        image = json.loads(docker(['image', 'inspect', 'redis:7-alpine']).stdout)[0]
        evidence['redisImageId'] = image['Id']
        # No pull, host port, persistent volume or connection to the shared demo.
        created = True  # Includes cleanup after a create command with an ambiguous outcome.
        docker(['create', '--pull=never', '--name', name, '--label', label + '=' + owner,
                '--network', 'none', '--memory', '128m', '--cpus', '1',
                '--tmpfs', '/data:rw,size=32m', image['Id'],
                'redis-server', '--appendonly', 'no', '--save', ''])
        docker(['start', name])
        deadline = time.monotonic() + 20
        while time.monotonic() < deadline:
            ready = docker(['exec', name, 'redis-cli', 'ping'], check=False)
            if ready.returncode == 0 and ready.stdout.strip() == 'PONG':
                break
            time.sleep(.2)
        else:
            raise ValueError('Isolated Redis did not become ready')
        volatile = config()
        rejection = persistence_eligibility(volatile)
        evidence.update(redisVersion=cli('INFO', 'server'), volatileConfig=volatile,
                        deploymentDecision=rejection)
        # Verify the observer can see an actual change on this same server;
        # this prevents a fixed always-reject check from passing the test.
        if json.loads(cli('CONFIG', 'SET', 'save', '60 1')) != 'OK':
            raise ValueError('Could not configure isolated RDB positive control')
        persistent = config()
        positive = persistence_eligibility(persistent)
        if json.loads(cli('CONFIG', 'SET', 'save', '')) != 'OK':
            raise ValueError('Could not restore isolated volatile setting')
        restored = config()
        checks = {
            'realVolatileConfiguration': volatile['appendonly'] == 'no' and volatile['save'] == '',
            'deploymentRejected': rejection['eligible'] is False
                and rejection['reason'] == 'PERSISTENCE_REQUIREMENT_NOT_MET',
            'realRdbControlObserved': persistent['appendonly'] == 'no' and persistent['save'] == '60 1'
                and positive['rdbQualifies'] is True and positive['eligible'] is True,
            'volatileRestoredAndRejected': restored == volatile
                and persistence_eligibility(restored)['eligible'] is False,
        }
        evidence.update(checks=checks, passed=all(checks.values()),
                        rdbControl={'config': persistent, 'decision': positive}, restoredConfig=restored)
    except Exception as error:
        evidence.update(passed=False, fixtureErrorType=type(error).__name__,
                        fixtureError='Redis deployment fixture or observation failed')
        raise
    finally:
        try:
            if created:
                inspected = docker(['container', 'inspect', name], check=False)
                if inspected.returncode == 0:
                    container = json.loads(inspected.stdout)[0]
                    if container.get('Config', {}).get('Labels', {}).get(label) != owner:
                        raise ValueError('Container cleanup ownership mismatch')
                    docker(['rm', '-f', container['Id']])
                    remaining = docker(['ps', '-aq', '--filter', 'label=' + label + '=' + owner]).stdout.strip()
                    if remaining:
                        raise ValueError('Owned container remains after cleanup')
                else:
                    # Distinguish absent from an unreachable Docker daemon.
                    remaining = docker(['ps', '-aq', '--filter', 'label=' + label + '=' + owner]).stdout.strip()
                    if remaining:
                        raise ValueError('Cannot inspect owned container for cleanup')
                evidence['cleanup'] = {'success': True, 'sharedVolumesChanged': False}
        except Exception:
            evidence.update(passed=False, cleanup={'success': False})
            raise
        finally:
            save_safe(output, evidence, os.environ.get('RDC_USER_AUTHORIZATION', ''))


if __name__ == '__main__':
    try:
        run(Path(sys.argv[1]))
    except Exception as error:
        print('Redis deployment fixture error: ' + type(error).__name__)
        raise SystemExit(2)
