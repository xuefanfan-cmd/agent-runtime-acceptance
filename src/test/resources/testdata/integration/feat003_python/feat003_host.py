"""Launch adapter for existing PythonProcessLauncher: arguments only, real Demo."""
import logging
import os
from pathlib import Path
import sys
from uuid import uuid4

if __name__ == '__main__':
    logging.basicConfig(level=logging.INFO)
    root = Path(os.environ['FEAT003_WORK_ROOT']) / ('workspace-' + uuid4().hex)
    root.mkdir(parents=True)
    os.environ['DEMO_WORKSPACE'] = str(root)
    # Core's local filesystem sandbox derives its root from process cwd.
    # Align it with the fresh workspace before importing/creating the Agent.
    os.chdir(root)
    # Prevent inherited unrelated deployment settings from selecting another store.
    for key in list(os.environ):
        if key.startswith(('REDIS_', 'OPENJIUWEN__', 'RUNTIME_DB_')):
            del os.environ[key]
    import json
    os.environ.update(json.loads(os.environ.get('FEAT003_RUNTIME_ENV', '{}')))
    if os.environ.get('FEAT003_PLUGINS'):
        # Actual distribution metadata on a process-local import path. Discovery
        # remains importlib.metadata in the unmodified Runtime.
        plugin_root = root / 'plugin-path'
        plugin_root.mkdir()
        for index, entry in enumerate(json.loads(os.environ['FEAT003_PLUGINS'])):
            metadata = plugin_root / f'feat003_fixture_{index}-0.1.dist-info'
            metadata.mkdir()
            (metadata / 'METADATA').write_text(f'Metadata-Version: 2.1\nName: feat003-fixture-{index}\nVersion: 0.1\n')
            (metadata / 'entry_points.txt').write_text('[openjiuwen.agent_runtime.redis_client]\n' + entry + '\n')
        sys.path.insert(0,str(plugin_root))
    demo_root = Path(os.environ['FEAT003_DEMO_ROOT'])
    # Import provider code without exposing unrelated egg-info left by earlier
    # Demo packaging. Only this case's FEAT003_PLUGINS metadata may be visible.
    import shutil
    provider_root=root/'provider-code'
    provider_root.mkdir()
    shutil.copyfile(demo_root/'plugins'/'redis-demo'/'demo_redis_plugin.py',provider_root/'demo_redis_plugin.py')
    sys.path.insert(0,str(provider_root))
    sys.argv = ['feat003_host', '--config', os.environ['FEAT003_CONFIG'],
                '--port', os.environ['FEAT003_PORT']]
    if os.environ.get('FEAT003_STORE_FACTORY'):
        sys.argv += ['--store-factory', os.environ['FEAT003_STORE_FACTORY']]
    from single_report_agent.runtime.application import main
    main()
