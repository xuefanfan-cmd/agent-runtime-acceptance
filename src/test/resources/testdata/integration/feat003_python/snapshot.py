"""Record source/dependency identities without dumping environment variables."""
import hashlib
import importlib.metadata
import json
import os
import platform
from pathlib import Path
import subprocess
import argparse

fixtures = Path(__file__).resolve().parent
root = fixtures.parents[5]
solution = root.parent / 'agent-solution'


def source_root(variable, default):
    return Path(os.environ.get(variable) or default).resolve()


products={
 'core':source_root('FEAT003_CORE_ROOT', root.parent / 'agent-core') / 'openjiuwen',
 'runtime':source_root('FEAT003_RUNTIME_ROOT', solution / 'common/agent-runtime-ext-python') / 'agent_runtime',
 'demo':source_root('FEAT003_DEMO_ROOT', solution / 'common/example/single-report-agent-python-demo') / 'src',
 'tests':fixtures,
}
manifest={'python':platform.python_version(),'dependencies':{},'sources':{}}
for name in ['redis','pytest','pytest-asyncio','a2a-sdk','uvicorn','fastapi','pydantic']:
    try:manifest['dependencies'][name]=importlib.metadata.version(name)
    except importlib.metadata.PackageNotFoundError:manifest['dependencies'][name]=None
for name,path in products.items():
    if not path.is_dir():
        raise SystemExit(f'{name} source directory not found: {path}')
    rows={str(file.relative_to(path)):hashlib.sha256(file.read_bytes()).hexdigest()
          for file in sorted(path.rglob('*.py')) if '__pycache__' not in file.parts}
    manifest['sources'][name]={'root':str(path),'files':rows,
        'aggregate_sha256':hashlib.sha256(json.dumps(rows,sort_keys=True).encode()).hexdigest()}
manifest['docker']=json.loads(subprocess.check_output(['docker','inspect',
 'feat003-report-demo-redis-1','feat003-report-demo-cluster-1-1',
 'feat003-report-demo-cluster-2-1','feat003-report-demo-cluster-3-1']))
manifest['docker']=[{'name':d['Name'],'image':d['Image'],'created':d['Created'],'state':d['State']['Status']} for d in manifest['docker']]
parser = argparse.ArgumentParser()
parser.add_argument('--output', default=str(root/'target/feature-acceptance-testing/feat003-python/source-snapshot.json'))
output = Path(parser.parse_args().output)
if output.exists():
    raise SystemExit(f'Refusing to overwrite existing evidence: {output}')
output.parent.mkdir(parents=True, exist_ok=True)
output.write_text(json.dumps(manifest,ensure_ascii=False,indent=2))
print(output)
