"""Exercise the installed official example through public Runtime assembly."""
import asyncio
import json
import logging
import os
from pathlib import Path
from uuid import uuid4
from agent_runtime.bootstrap.cache_wiring import build_a2a_stores_with_init
from agent_runtime.bootstrap.config.loader import ConfigSource,SourceKind

async def main():
    logging.basicConfig(level=logging.INFO)
    source=Path(os.environ['FEAT003_EXAMPLE_CONFIG'])
    _,cache,_=build_a2a_stores_with_init((ConfigSource(SourceKind.FILE,str(source)),))
    key='feat003-official-example:'+uuid4().hex
    try:
        assert type(cache).__name__=='ExampleRedisStorage'
        await cache.set(key,b'\x00\xffexample',ttl_s=30)
        assert await cache.get(key)==b'\x00\xffexample'
        await cache.delete(key)
        assert await cache.hincrby(key,'count',1,ttl_s=30)==1
        try:await cache.eval('return 1',[key])
        except NotImplementedError:pass
        else:raise AssertionError('Example must explicitly reject unsupported eval')
        print(json.dumps({'F01':'PASS','implementation':type(cache).__name__}))
    finally:
        await cache.delete(key);await cache.aclose()

asyncio.run(main())
