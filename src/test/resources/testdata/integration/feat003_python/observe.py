"""External Redis read-only observation for demo-owned storage namespaces."""
import asyncio
import json
import sys
from uuid import uuid4
from pathlib import Path
import redis.asyncio as redis
from agent_runtime.bootstrap.cache_wiring import build_cache_if_configured
from agent_runtime.bootstrap.config.loader import ConfigSource,SourceKind
from agent_runtime.application.todolist_seam import TodolistSeam

async def main():
    action=sys.argv[1]
    if action=='todo':
        cache=build_cache_if_configured((ConfigSource(SourceKind.FILE,sys.argv[2]),))
        try:
            value=await TodolistSeam(cache,key_prefix='report-demo:todo:').load(sys.argv[3])
            print(json.dumps({'todo':json.loads(value) if value else None}))
        finally:await cache.aclose()
    elif action=='ttl':
        import hashlib
        raw=redis.Redis(port=16383,db=int(sys.argv[2]))
        try:
            keys=[key async for key in raw.scan_iter()]
            entries={hashlib.sha256(key).hexdigest():await raw.ttl(key) for key in keys}
            print(json.dumps({'ttls':list(entries.values()),'entries':entries}))
        finally:await raw.aclose()
    elif action=='direct-client':
        import os,tempfile,logging
        from agent_runtime.adapters.outbound.cache_redis.factory import build_cache_store,CacheConfig
        root=Path(tempfile.mkdtemp(prefix='feat003-client-'))
        meta=root/'feat003_broken-0.1.dist-info';meta.mkdir()
        (meta/'METADATA').write_text('Metadata-Version: 2.1\nName: feat003-broken\nVersion: 0.1\n')
        (meta/'entry_points.txt').write_text('[openjiuwen.agent_runtime.redis_client]\nbroken=not_available_feat003:Broken\n')
        sys.path.insert(0,str(root))
        from importlib.metadata import entry_points
        assert any(e.name=='broken' for e in entry_points(group='openjiuwen.agent_runtime.redis_client'))
        raw=redis.Redis(port=16383);cache=build_cache_store(CacheConfig(),client=raw);key='feat003-direct:'+uuid4().hex
        try:
            await cache.set(key,b'direct-client',ttl_s=30)
            assert await cache.get(key)==b'direct-client'
            print(json.dumps({'C11':'PASS'}))
        finally:
            await cache.delete(key);await cache.aclose();await raw.aclose()

asyncio.run(main())
