"""Customer SPI stimulus. No patching of Runtime assembly or discovery."""
import json
import os
from pathlib import Path
from demo_redis_plugin import DemoRedisStore

def audit(event, **fields):
    with (Path(os.environ['FEAT003_WORK_ROOT'])/'plugin-audit.jsonl').open('a') as stream:
        stream.write(json.dumps({'event':event,**fields})+'\n')

class Store(DemoRedisStore):
    def __init__(self):
        audit('construct',implementation=type(self).__name__)
        super().__init__()
    async def aclose(self):
        audit('close',implementation=type(self).__name__)
        await super().aclose()

class Other(Store):pass

class CloseError(Store):
    async def aclose(self):
        await super().aclose()
        raise RuntimeError('CLOSE-SECRET-CANARY')

class Broken:
    def __init__(self):
        audit('broken-constructor')
        raise RuntimeError('FEAT003-SECRET-CANARY password=fixture-password')

class NeedsArgument:
    def __init__(self, required):pass

class Empty:
    def __new__(cls):return None

def function_provider():return None

def host_store():return Store()
