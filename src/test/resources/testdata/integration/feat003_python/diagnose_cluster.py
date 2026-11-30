"""Bounded dependency control; diagnostic evidence, not an acceptance oracle."""
import asyncio
import json
import traceback
from uuid import uuid4
import redis
from redis.asyncio.cluster import RedisCluster, ClusterNode
from redis.asyncio.retry import Retry
from redis.backoff import NoBackoff

async def trial(warm):
    client = RedisCluster(startup_nodes=[ClusterNode('127.0.0.1',17301)],
                          retry=Retry(NoBackoff(),0))
    key = 'feat003-diagnostic:' + uuid4().hex
    try:
        if warm=='initialize':
            await client.initialize()
        elif warm:
            await client.exists(key)
        outcomes = await asyncio.gather(*(client.hincrby(key,'n',1) for _ in range(40)),
                                        return_exceptions=True)
        errors = [v for v in outcomes if isinstance(v,BaseException)]
        print(json.dumps({'redis':redis.__version__,'warm':warm,'calls':40,'errors':len(errors)}))
        if errors:
            traceback.print_exception(errors[0])
    finally:
        await client.aclose()
        observer = RedisCluster(startup_nodes=[ClusterNode('127.0.0.1',17301)])
        await observer.delete(key)
        await observer.aclose()

async def main():
    for _ in range(3):
        await trial(False)
        await trial(True)
        await trial('initialize')

asyncio.run(main())
