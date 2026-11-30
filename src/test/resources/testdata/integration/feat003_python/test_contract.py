"""L2 public SPI contract on real Redis. Separate from Agent blackbox results."""
import asyncio
import inspect
import os
from pathlib import Path
from uuid import uuid4
import pytest
import redis.asyncio as redis
from redis.asyncio.cluster import RedisCluster, ClusterNode
from agent_runtime.bootstrap.cache_wiring import build_cache_if_configured
from agent_runtime.bootstrap.config.loader import ConfigSource, SourceKind
from agent_runtime.adapters.outbound.cache_redis.customer import CustomerRuntimeRedisClient
from agent_runtime.application.todolist_seam import TodolistSeam
from agent_runtime.ports.cache import RuntimeRedisClient

DEFAULT_DEMO = Path(__file__).resolve().parents[6].parent / 'agent-solution/common/example/single-report-agent-python-demo'
ROOT = Path(os.environ.get('FEAT003_DEMO_ROOT') or DEFAULT_DEMO).resolve()

def make(mode):
    file=ROOT/'resources'/('application-cluster.yml' if mode=='cluster' else 'application-scenario.yml')
    cache=build_cache_if_configured((ConfigSource(SourceKind.FILE,str(file)),))
    return CustomerRuntimeRedisClient(cache) if mode=='customer' else cache

def observer(mode):
    if mode=='cluster':return RedisCluster(startup_nodes=[ClusterNode('127.0.0.1',17301)],decode_responses=False)
    return redis.Redis(host='127.0.0.1',port=16383,decode_responses=False)

@pytest.fixture(params=['standalone','cluster','customer'])
async def backend(request):
    cache=make(request.param); raw=observer(request.param)
    prefix='feat003-acceptance:'+uuid4().hex+':'
    keys=[prefix+str(i) for i in range(5)]
    try:
        await raw.ping()
        yield cache,raw,keys,request.param
    finally:
        for key in keys:
            await raw.delete(key)
        await cache.aclose();await raw.aclose()

@pytest.mark.asyncio
async def test_feat003_d1(backend):
    """FEAT-003-D1 public contract scenario."""
    c,r,k,_=backend
    assert await c.get(k[0]) is None
    for value in [b'\x00\xffalpha',b'', '采购'.encode()]:
        await c.set(k[0],value,ttl_s=30);assert await c.get(k[0])==value
    await c.setex(k[0],40,b'replaced');assert await c.get(k[0])==b'replaced'

@pytest.mark.asyncio
async def test_feat003_d2(backend):
    """FEAT-003-D2 public contract scenario."""
    c,r,k,mode=backend
    peers=[make(mode) for _ in range(4)]
    try:
        if os.environ.get('FEAT003_WARM_CLIENTS'):
            for p in peers:await p.exists(k[0])
        values=await asyncio.gather(*(peers[n%4].setnx(k[0],str(n).encode(),ttl_s=30) for n in range(40)),return_exceptions=True)
        assert not any(isinstance(v,BaseException) for v in values), [repr(v) for v in values if isinstance(v,BaseException)]
        assert sum(values)==1
        value=await c.get(k[0]);assert not await c.setnx(k[0],b'changed',ttl_s=30)
        assert await c.get(k[0])==value and 0<await r.ttl(k[0])<=30
    finally:
        for p in peers:await p.aclose()

@pytest.mark.asyncio
async def test_feat003_d3(backend):
    """FEAT-003-D3 public contract scenario."""
    c,r,k,_=backend
    assert not await c.exists(k[0]);await c.delete(k[0])
    await c.set(k[0],b'owner',ttl_s=30)
    assert not await c.delete_if_equals(k[0],b'other')
    assert await c.get(k[0])==b'owner'
    assert await c.delete_if_equals(k[0],b'owner')
    assert not await c.exists(k[0]);await c.delete(k[0])

@pytest.mark.asyncio
async def test_feat003_d4(backend):
    """FEAT-003-D4 public contract scenario."""
    c,r,k,_=backend
    await c.set(k[0],b'a',ttl_s=30);await c.set(k[1],b'b',ttl_s=30)
    assert await c.mget([k[1],k[2],k[0],k[1]])==[b'b',None,b'a',b'b']

@pytest.mark.asyncio
async def test_feat003_d5_normal(backend):
    """FEAT-003-D5 public contract scenario."""
    c,r,k,_=backend
    for key in k:await c.set(key,b'x',ttl_s=30)
    result=[key async for key in c.scan(k[0].rsplit(':',1)[0]+':*',count=1)]
    assert set(result)=={key.encode() for key in k}

@pytest.mark.asyncio
async def test_feat003_e11(backend):
    """FEAT-003-E11 public contract scenario."""
    c,r,k,_=backend
    await c.set(k[0],b'string',ttl_s=30)
    with pytest.raises(Exception) as caught:await c.hset(k[0],'f',b'x',ttl_s=30)
    assert 'WRONGTYPE' in str(caught.value)
    assert await c.get(k[0])==b'string'

@pytest.mark.asyncio
async def test_feat003_d6(backend):
    """FEAT-003-D6 public contract scenario."""
    c,r,k,_=backend
    assert await c.hget(k[0],'a') is None and await c.hgetall(k[0])=={}
    assert await c.hset(k[0],'字段',b'\x00\xff',ttl_s=30)==1
    assert await c.hset(k[0],'字段',b'x',ttl_s=30)==0
    assert await c.hget(k[0],'字段')==b'x'
    assert await c.hgetall(k[0])=={'字段':b'x'}
    assert await c.hdel(k[0],'字段','missing')==1
    assert await c.hdel(k[0],'missing')==0
    fields=[f'field-{n}' for n in range(20000)]
    # Independent setup isolates bulk hdel from the single-field hset contract.
    await r.hset(k[1],mapping={field:b'value' for field in fields})
    assert await c.hdel(k[1],*fields)==20000
    assert await r.hlen(k[1])==0
    assert await c.hdel(k[1],*fields)==0

@pytest.mark.asyncio
async def test_feat003_d15(backend):
    """FEAT-003-D15 public contract scenario."""
    c,r,k,_=backend
    await r.hset(k[1],mapping={b'ok':b'a',b'\xff':b'b'})
    with pytest.raises(ValueError):await c.hgetall(k[1])

@pytest.mark.asyncio
async def test_feat003_d7(backend):
    """FEAT-003-D7 public contract scenario."""
    c,r,k,_=backend
    members=[f'member-{n}' for n in range(20000)]
    assert await c.sadd(k[0],*members,ttl_s=30)==20000
    assert await r.smembers(k[0])=={member.encode() for member in members}
    assert await c.sadd(k[0],*members,ttl_s=30)==0
    assert await c.sismember(k[0],members[-1])
    assert not await c.sismember(k[0],'absent')
    assert await c.srem(k[0],*members)==20000
    assert await r.scard(k[0])==0
    assert await c.srem(k[0],'absent')==0

@pytest.mark.asyncio
async def test_feat003_d8(backend):
    """FEAT-003-D8 public contract scenario."""
    c,r,k,mode=backend
    peers=[make(mode) for _ in range(4)]
    try:
        if os.environ.get('FEAT003_WARM_CLIENTS'):
            for p in peers:await p.exists(k[0])
        values=await asyncio.gather(*(peers[n%4].hincrby(k[0],'count',1,ttl_s=30) for n in range(200)),return_exceptions=True)
        assert not any(isinstance(v,BaseException) for v in values), [repr(v) for v in values if isinstance(v,BaseException)]
        assert sorted(values)==list(range(1,201))
        assert await c.hget(k[0],'count')==b'200'
        assert 0<await r.ttl(k[0])<=30
    finally:
        for p in peers:await p.aclose()

@pytest.mark.asyncio
async def test_feat003_d9(backend):
    """FEAT-003-D9 public contract scenario."""
    c,r,k,mode=backend
    await c.set(k[0],b'PENDING',ttl_s=30)
    script="if redis.call('GET',KEYS[1]) == 'PENDING' then redis.call('SET',KEYS[1],'RUNNING','EX',30);return 1 end;return 0"
    peers=[make(mode) for _ in range(4)]
    try:
        if os.environ.get('FEAT003_WARM_CLIENTS'):
            for p in peers:await p.exists(k[0])
        values=await asyncio.gather(*(peers[n%4].eval(script,[k[0]]) for n in range(40)),return_exceptions=True)
        assert not any(isinstance(v,BaseException) for v in values), [repr(v) for v in values if isinstance(v,BaseException)]
        assert sum(values)==1 and await c.get(k[0])==b'RUNNING'
        assert await c.eval("return {'bytes',7,{8},false}",[k[0]])==[b'bytes',7,[8],None]
    finally:
        for p in peers:await p.aclose()

@pytest.mark.asyncio
async def test_feat003_d10(backend):
    """FEAT-003-D10 public contract scenario."""
    c,r,k,_=backend
    await c.set(k[0],b'keep',ttl_s=60)
    for ttl in [0,-1,True,1.5,None,2**53+1,'3']:
        calls=[lambda:c.set(k[0],b'bad',ttl_s=ttl),lambda:c.setex(k[0],ttl,b'bad'),
               lambda:c.setnx(k[0],b'bad',ttl_s=ttl),lambda:c.hset(k[1],'a',b'bad',ttl_s=ttl),
               lambda:c.sadd(k[2],'bad',ttl_s=ttl),lambda:c.hincrby(k[3],'a',1,ttl_s=ttl)]
        for call in calls:
            with pytest.raises(ValueError):await call()
    assert await c.get(k[0])==b'keep'
    assert await c.mget(k[1:])==[None]*4

@pytest.mark.asyncio
async def test_feat003_d11(backend):
    """FEAT-003-D11 public contract scenario."""
    c,r,k,_=backend
    for call in [lambda:c.hdel(k[0]),lambda:c.sadd(k[0],ttl_s=30),lambda:c.srem(k[0]),
                 lambda:c.eval('return 1',[]),lambda:c.eval('return 1',k[:2])]:
        with pytest.raises(ValueError):await call()
    assert not await c.exists(k[0])

@pytest.mark.asyncio
async def test_feat003_d12(backend):
    """FEAT-003-D12 public contract scenario."""
    c,r,k,_=backend
    calls=[lambda ttl:c.set(k[0],b'x',ttl_s=ttl),lambda ttl:c.setex(k[0],ttl,b'x'),
           lambda ttl:c.setnx(k[0],b'x',ttl_s=ttl),lambda ttl:c.hset(k[1],'a',b'x',ttl_s=ttl),
           lambda ttl:c.sadd(k[2],'x',ttl_s=ttl),lambda ttl:c.hincrby(k[3],'a',1,ttl_s=ttl)]
    for i,call in enumerate(calls):
        key=k[max(0,i-2)]
        await c.delete(key)
        await call(10);assert 8<=await r.ttl(key)<=10
        if i==2:
            before=await r.pttl(key)
            assert not await call(30)
            assert 0<await r.pttl(key)<=before
            assert await c.get(key)==b'x'
            await c.delete(key)
        await call(30);assert 28<=await r.ttl(key)<=30

@pytest.mark.asyncio
async def test_feat003_d13(backend):
    """FEAT-003-D13 public contract scenario."""
    c,r,k,_=backend
    seam=TodolistSeam(c,key_prefix=k[0])
    try:
        await seam.save('a',b'\x00\xffnot-json')
        assert await seam.load('a')==b'\x00\xffnot-json'
        assert await seam.load('b') is None
        assert await r.ttl(k[0]+'a')==-1
        await seam.clear('a');assert await seam.load('a') is None
    finally:await seam.clear('a');await seam.clear('b')

@pytest.mark.asyncio
async def test_feat003_d17(backend):
    """FEAT-003-D17: Feature 5.1.4 / Python L2 5.3: direct externally governed writes."""
    c,r,k,_=backend
    payload=b'\x00\xffexternally-governed'
    await c.write_externally_governed(k[0],payload)
    assert await c.get(k[0])==payload
    assert await r.ttl(k[0])==-1
    await c.write_externally_governed(k[0],b'replaced')
    assert await c.get(k[0])==b'replaced'
    assert await r.ttl(k[0])==-1


def test_feat003_c12():
    """FEAT-003-C12 public contract scenario."""
    expected={'get','set','setex','setnx','delete','delete_if_equals','exists','write_externally_governed','mget','scan','aclose','hset','hget','hdel','hgetall','sadd','sismember','srem','hincrby','eval'}
    actual={n for n,v in vars(RuntimeRedisClient).items() if not n.startswith('_') and callable(v)}
    assert actual==expected
    for name in ['set','setex','setnx','hset','sadd','hincrby']:
        assert inspect.signature(getattr(RuntimeRedisClient,name)).parameters['ttl_s'].default is inspect.Parameter.empty

@pytest.mark.asyncio
async def test_feat003_c10():
    """FEAT-003-C10 public contract scenario."""
    class OnlyOld(RuntimeRedisClient):pass
    for c in [OnlyOld(),CustomerRuntimeRedisClient(object())]:
        calls={'hset':lambda:c.hset('k','f',b'x',ttl_s=30),'hget':lambda:c.hget('k','f'),
               'hdel':lambda:c.hdel('k','f'),'hgetall':lambda:c.hgetall('k'),
               'sadd':lambda:c.sadd('k','m',ttl_s=30),'sismember':lambda:c.sismember('k','m'),
               'srem':lambda:c.srem('k','m'),'hincrby':lambda:c.hincrby('k','f',1,ttl_s=30),
               'eval':lambda:c.eval('return 1',['k'])}
        for name,call in calls.items():
            with pytest.raises(NotImplementedError,match=name):await call()
