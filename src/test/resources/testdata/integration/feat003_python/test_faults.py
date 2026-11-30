"""Real Redis behind an external RESP fault proxy. No product monkeypatches."""
import asyncio
from collections import Counter
from uuid import uuid4
import pytest
import redis.asyncio as redis
from agent_runtime.adapters.outbound.cache_redis.factory import build_cache_store, CacheConfig, StandaloneConfig
from agent_runtime.adapters.outbound.cache_redis.resilient import RetryPolicy

async def frame(reader):
    line=await reader.readline()
    if not line: raise EOFError()
    kind=line[:1]; value=line[1:-2]; raw=line
    if kind in (b'$',b'!',b'='):
        n=int(value)
        if n>=0:
            payload=await reader.readexactly(n+2);raw+=payload;value=payload[:-2]
        else:value=None
    elif kind in (b'*',b'~',b'>',b'%'):
        count=int(value); value=[]
        for _ in range(max(0,count)*(2 if kind==b'%' else 1)):
            part,item=await frame(reader);raw+=part;value.append(item)
    return raw,value

class Proxy:
    def __init__(self):
        self.counts=Counter();self.drop=0;self.target=None;self.tasks=set();self.writers=set();self.fail_after=0
        self.upstream_port=16383
        self.port_map={}
        self.topology_port_map={}
        self.redirections=0
        self.init_gate=None
        self.init_arrived=asyncio.Event()
        self.reject_auth=False
    async def __aenter__(self):
        self.server=await asyncio.start_server(self.handle,'127.0.0.1',0)
        self.port=self.server.sockets[0].getsockname()[1];return self
    async def handle(self,reader,writer):
        task=asyncio.current_task();self.tasks.add(task);self.writers.add(writer);up=None
        try:
            source,up=await asyncio.open_connection('127.0.0.1',self.upstream_port);self.writers.add(up)
            while True:
                raw,parts=await frame(reader);command=parts[0].decode().upper();self.counts[command]+=1
                if command=='CLUSTER' and self.init_gate is not None:
                    self.init_arrived.set()
                    await self.init_gate.wait()
                if self.reject_auth and (command=='AUTH' or command=='HELLO' and b'AUTH' in parts):
                    writer.write(b'-WRONGPASS invalid username-password pair\r\n');await writer.drain();continue
                up.write(raw);await up.drain();response,_=await asyncio.wait_for(frame(source),5)
                if response.startswith((b'-MOVED ',b'-ASK ')):self.redirections+=1
                if command=='CLUSTER' or response.startswith((b'-MOVED ',b'-ASK ')):
                    mapping=self.topology_port_map if command=='CLUSTER' and self.topology_port_map else self.port_map
                    for original,mapped in mapping.items():
                        response=response.replace(f':{original}\r\n'.encode(),f':{mapped}\r\n'.encode())
                        response=response.replace(f'$5\r\n{original}\r\n'.encode(),f'${len(str(mapped))}\r\n{mapped}\r\n'.encode())
                if self.target=='CLUSTER_DATA' and command not in ('HELLO','AUTH','CLIENT','SELECT','PING','CLUSTER','COMMAND'):
                    if self.drop:
                        self.drop-=1;break
                if (command==self.target or self.target=='DATA' and command not in ('HELLO','AUTH','CLIENT','SELECT','PING')) and self.drop and self.counts[command]>self.fail_after:
                    self.drop-=1;break  # Redis executed; only the reply is discarded.
                writer.write(response);await writer.drain()
        except (EOFError,ConnectionError,asyncio.IncompleteReadError,TimeoutError):pass
        finally:
            for item in (writer,up):
                if item:
                    item.close();self.writers.discard(item)
            self.tasks.discard(task)
    async def __aexit__(self,*args):
        self.server.close()
        for writer in list(self.writers):writer.close()
        pending=list(self.tasks)
        for task in pending:task.cancel()
        if pending:await asyncio.gather(*pending,return_exceptions=True)
        await self.server.wait_closed()

def make(proxy,attempts=1):
    return build_cache_store(CacheConfig(standalone=StandaloneConfig(host='127.0.0.1',port=proxy.port),
        retry=RetryPolicy(max_attempts=attempts,base_delay_s=.05,max_delay_s=.1)))

def operations(c,key):
    return {'get':('GET',lambda:c.get(key)), 'set':('SET',lambda:c.set(key,b'x',ttl_s=30)),
        'setex':('SETEX',lambda:c.setex(key,30,b'x')), 'setnx':('SET',lambda:c.setnx(key,b'x',ttl_s=30)),
        'delete':('DEL',lambda:c.delete(key)), 'exists':('EXISTS',lambda:c.exists(key)),
        'mget':('MGET',lambda:c.mget([key])),
        'delete_if_equals':('EVAL',lambda:c.delete_if_equals(key,b'x')),
        'hset':('EVAL',lambda:c.hset(key,'f',b'x',ttl_s=30)),
        'hget':('HGET',lambda:c.hget(key,'f')), 'hgetall':('HGETALL',lambda:c.hgetall(key)),
        'hdel':('HDEL',lambda:c.hdel(key,'f')),
        'sadd':('EVAL',lambda:c.sadd(key,'m',ttl_s=30)),
        'srem':('SREM',lambda:c.srem(key,'m')), 'sismember':('SISMEMBER',lambda:c.sismember(key,'m')),
        'hincrby':('EVAL',lambda:c.hincrby(key,'n',1,ttl_s=30)),
        'eval':('EVAL',lambda:c.eval('return 1',[key])),
        'write_externally_governed':('SET',lambda:c.write_externally_governed(key,b'x'))}

@pytest.mark.asyncio
@pytest.mark.parametrize('name',list(operations(None,'k')))
async def test_feat003_e1(name):
    """FEAT-003-E1 public contract scenario."""
    async with Proxy() as p:
        c=make(p);key='feat003-fault:'+uuid4().hex
        command,call=operations(c,key)[name]
        p.target='DATA';p.drop=99
        try:
            with pytest.raises(Exception) as caught:await call()
            assert type(caught.value).__name__=='RedisUnavailableError'
            assert sum(n for cmd,n in p.counts.items() if cmd not in ('HELLO','AUTH','CLIENT','SELECT','PING'))==1
        finally:
            await c.aclose()
            raw=redis.Redis(port=16383);await raw.delete(key);await raw.aclose()

@pytest.mark.asyncio
@pytest.mark.parametrize('name',['hset','sadd','hdel','srem','hincrby','eval'])
async def test_feat003_e3(name):
    """FEAT-003-E3 public contract scenario."""
    async with Proxy() as p:
        c=make(p,3);key='feat003-fault:'+uuid4().hex
        command,call=operations(c,key)[name];p.target='DATA';p.drop=99
        try:
            with pytest.raises(Exception) as caught:await call()
            assert type(caught.value).__name__=='RedisUnavailableError'
            assert caught.value.retryable is False and caught.value.outcome_unknown is True
            assert sum(n for cmd,n in p.counts.items() if cmd not in ('HELLO','AUTH','CLIENT','SELECT','PING'))==1
        finally:
            await c.aclose()
            raw=redis.Redis(port=16383);await raw.delete(key);await raw.aclose()

@pytest.mark.asyncio
@pytest.mark.parametrize('drops',[2,99])
async def test_feat003_e2(drops):
    """FEAT-003-E2 public contract scenario."""
    async with Proxy() as p:
        c=make(p,3);p.target='GET';p.drop=drops
        start=asyncio.get_running_loop().time()
        try:
            if drops==2:assert await c.get('feat003-never-created:'+uuid4().hex) is None
            else:
                with pytest.raises(Exception) as caught:await c.get('feat003-never-created:'+uuid4().hex)
                assert type(caught.value).__name__=='RedisUnavailableError'
            assert p.counts['GET']==3
            assert .14<=asyncio.get_running_loop().time()-start<5
        finally:await c.aclose()

@pytest.mark.asyncio
async def test_feat003_d10_wire():
    """FEAT-003-D10 public contract scenario."""
    async with Proxy() as p:
        c=make(p)
        try:
            for ttl in [0,-1,True,1.5,None,2**53+1,'3']:
                for call in [lambda:c.set('k',b'x',ttl_s=ttl),lambda:c.setex('k',ttl,b'x'),
                             lambda:c.setnx('k',b'x',ttl_s=ttl),lambda:c.hset('k','f',b'x',ttl_s=ttl),
                             lambda:c.sadd('k','m',ttl_s=ttl),lambda:c.hincrby('k','f',1,ttl_s=ttl)]:
                    with pytest.raises(ValueError):await call()
            assert sum(p.counts.values())==0
        finally:await c.aclose()

@pytest.mark.asyncio
async def test_feat003_d11_wire():
    """FEAT-003-D11 public contract scenario."""
    async with Proxy() as p:
        c=make(p)
        try:
            for call in [lambda:c.hdel('k'),lambda:c.sadd('k',ttl_s=30),lambda:c.srem('k'),
                         lambda:c.eval('return 1',[]),lambda:c.eval('return 1',['a','b'])]:
                with pytest.raises(ValueError):await call()
            assert sum(p.counts.values())==0
        finally:await c.aclose()

@pytest.mark.asyncio
async def test_feat003_d14():
    """FEAT-003-D14 public contract scenario."""
    async with Proxy() as p:
        c=make(p,3);raw=redis.Redis(port=16383);prefix='feat003-scan:'+uuid4().hex+':'
        keys=[prefix+str(n) for n in range(300)]
        try:
            await raw.mset({key:b'x' for key in keys})
            p.target='SCAN';p.drop=99;p.fail_after=1
            produced=[]
            with pytest.raises(Exception) as caught:
                async for key in c.scan(prefix+'*',count=100):produced.append(key)
            assert type(caught.value).__name__=='RedisUnavailableError'
            assert produced and p.counts['SCAN']==2
        finally:
            await raw.delete(*keys);await raw.aclose();await c.aclose()

@pytest.mark.asyncio
@pytest.mark.parametrize('name',['set','setex','setnx','hset','sadd','hincrby'])
async def test_feat003_d16(name):
    """FEAT-003-D16 public contract scenario."""
    async with Proxy() as p:
        c=make(p);raw=redis.Redis(port=16383);key='feat003-atomic:'+uuid4().hex
        _,call=operations(c,key)[name];p.target='DATA';p.drop=1
        try:
            with pytest.raises(Exception) as caught:await call()
            assert type(caught.value).__name__=='RedisUnavailableError'
            assert await raw.exists(key)==1
            assert 0<await raw.ttl(key)<=30
            assert sum(n for cmd,n in p.counts.items() if cmd not in ('HELLO','AUTH','CLIENT','SELECT','PING'))==1
        finally:
            await raw.delete(key);await raw.aclose();await c.aclose()

@pytest.mark.asyncio
@pytest.mark.parametrize('name',list(operations(None,'k')))
@pytest.mark.parametrize('attempts',[1,3])
async def test_feat003_e7(name,attempts,caplog):
    """FEAT-003-E7 public contract scenario."""
    import traceback
    async with Proxy() as p:
        c=make(p,attempts);p.target='DATA';p.drop=99
        key='KEY-SECRET-'+uuid4().hex
        value=('VALUE-SECRET-'+uuid4().hex).encode()
        _,call=operations(c,key)[name]
        writes={
            'set':lambda:c.set(key,value,ttl_s=30),
            'setex':lambda:c.setex(key,30,value),
            'setnx':lambda:c.setnx(key,value,ttl_s=30),
            'hset':lambda:c.hset(key,'f',value,ttl_s=30),
            'sadd':lambda:c.sadd(key,value.decode(),ttl_s=30),
            'write_externally_governed':lambda:c.write_externally_governed(key,value),
        }
        call=writes.get(name,call)
        try:
            with pytest.raises(Exception) as caught:await call()
            assert type(caught.value).__name__=='RedisUnavailableError'
            exposed=''.join(traceback.format_exception(caught.value))+caplog.text
            assert key not in exposed and value.decode() not in exposed
        finally:
            await c.aclose()
            raw=redis.Redis(port=16383);await raw.delete(key);await raw.aclose()


@pytest.mark.asyncio
@pytest.mark.parametrize('name',[*operations(None,'k'),'scan'])
@pytest.mark.parametrize('attempts',[1,3])
async def test_feat003_e7_cluster(name,attempts,caplog):
    """FEAT-003-E7: L2 9.1/10.2: real cluster runtime faults, no private component access.

    Proxies relay actual cluster responses, replacing only advertised ports so
    all discovered connections remain observable. No command result is faked.
    """
    import logging
    import traceback
    from contextlib import AsyncExitStack
    from redis.asyncio.cluster import RedisCluster,ClusterNode
    from agent_runtime.adapters.outbound.cache_redis.factory import ClusterConfig
    ports=[17301,17302,17303]
    async with AsyncExitStack() as scope:
        proxies=[]
        for port in ports:
            proxy=Proxy();proxy.upstream_port=port
            await scope.enter_async_context(proxy);proxies.append(proxy)
        mapping={port:proxy.port for port,proxy in zip(ports,proxies)}
        for proxy in proxies:proxy.port_map=mapping
        caplog.set_level(logging.INFO,logger='agent_runtime')
        c=build_cache_store(CacheConfig(endpoint_type='cluster',
            cluster=ClusterConfig(nodes=[f'127.0.0.1:{p.port}' for p in proxies]),
            retry=RetryPolicy(max_attempts=attempts,base_delay_s=.05,max_delay_s=.1)))
        key='KEY-SECRET-'+uuid4().hex;value=('VALUE-SECRET-'+uuid4().hex).encode()
        raw=RedisCluster(startup_nodes=[ClusterNode('127.0.0.1',17301)],decode_responses=False)
        async def scan():
            return [item async for item in c.scan(key+'*')]
        try:
            # Establish actual topology before injecting a runtime fault.
            assert await asyncio.wait_for(c.get(key),15) is None
            calls={
                'set':lambda:c.set(key,value,ttl_s=30),
                'setex':lambda:c.setex(key,30,value),
                'setnx':lambda:c.setnx(key,value,ttl_s=30),
                'hset':lambda:c.hset(key,'f',value,ttl_s=30),
                'sadd':lambda:c.sadd(key,value.decode(),ttl_s=30),
                'write_externally_governed':lambda:c.write_externally_governed(key,value),
                'scan':scan,
            }
            call=calls.get(name)
            if call is None:_,call=operations(c,key)[name]
            before=sum(sum(p.counts.values()) for p in proxies)
            for proxy in proxies:proxy.target='CLUSTER_DATA';proxy.drop=99
            with pytest.raises(Exception) as caught:
                await asyncio.wait_for(call(),timeout=15)
            assert type(caught.value).__name__=='RedisUnavailableError'
            assert sum(sum(p.counts.values()) for p in proxies)>before
            # L2 9.1 prohibits business keys/values in logs. L2 10.2's
            # additional exception prohibition concerns credentials, not all
            # business values in the underlying library's exception chain.
            runtime_logs='\n'.join(r.getMessage() for r in caplog.records if r.name.startswith('agent_runtime'))
            assert key not in caplog.text and value.decode() not in caplog.text
            assert '127.0.0.1' not in runtime_logs
            assert 'password' not in runtime_logs.lower()
            assert 'endpoint_type=cluster' in runtime_logs
        finally:
            print('proxy_command_counts', [dict(p.counts) for p in proxies],flush=True)
            await asyncio.wait_for(c.aclose(),5)
            try:await asyncio.wait_for(raw.delete(key),10)
            finally:await asyncio.wait_for(raw.aclose(),5)


@pytest.mark.asyncio
@pytest.mark.parametrize('mode',['decrypt-failure','authentication-failure'])
async def test_feat003_e7_cluster_credentials(mode,caplog):
    """FEAT-003-E7 public contract scenario."""
    import logging
    import traceback
    from agent_runtime.adapters.outbound.cache_redis.factory import ClusterConfig
    cipher='SYNTHETIC-CIPHER-'+uuid4().hex
    plain='SYNTHETIC-PASSWORD-'+uuid4().hex
    class Decryptor:
        def decrypt(self,value,*,scene):
            assert value==cipher and scene=='redis_password'
            if mode=='decrypt-failure':raise RuntimeError(cipher+' '+plain)
            return plain
    config=CacheConfig(endpoint_type='cluster',cluster=ClusterConfig(
        nodes=['127.0.0.1:17301','127.0.0.1:17302','127.0.0.1:17303'],encrypted_password=cipher))
    caplog.set_level(logging.INFO,logger='agent_runtime')
    cache=None
    proxy=None
    try:
        if mode=='authentication-failure':
            # The existing cluster uses nopass; simulate a server rejecting AUTH
            # at the socket boundary without changing shared cluster settings.
            proxy=Proxy();proxy.upstream_port=17301;proxy.reject_auth=True
            await proxy.__aenter__()
            config=CacheConfig(endpoint_type='cluster',cluster=ClusterConfig(
                nodes=[f'127.0.0.1:{proxy.port}'],encrypted_password=cipher))
        with pytest.raises(Exception) as caught:
            cache=build_cache_store(config,decryptor=Decryptor())
            await asyncio.wait_for(cache.get('feat003-auth-check'),15)
        assert type(caught.value).__name__ in ('ValueError','AuthenticationError','RedisClusterException','RedisUnavailableError')
        exposed=''.join(traceback.format_exception(caught.value))+caplog.text
        assert cipher not in exposed and plain not in exposed
        if proxy is not None:assert proxy.counts['HELLO']+proxy.counts['AUTH']>0
        runtime_logs='\n'.join(r.getMessage() for r in caplog.records if r.name.startswith('agent_runtime'))
        assert '127.0.0.1' not in runtime_logs
    finally:
        if cache is not None:await asyncio.wait_for(cache.aclose(),5)
        if proxy is not None:await proxy.__aexit__(None,None,None)


@pytest.mark.asyncio
@pytest.mark.parametrize('mode',['init_failure','init_cancel','stale_topology','get_no_retry','hincrby_no_retry','eval_no_retry'])
async def test_cluster_fix_boundaries(mode,caplog):
    """PR1159 regression through public APIs and actual Redis socket traffic.

    A stale topology response deliberately misroutes a slot; the genuine Redis
    MOVED response must recover it. No shared cluster slot configuration changes.
    """
    from contextlib import AsyncExitStack
    from redis.asyncio.cluster import RedisCluster,ClusterNode
    from agent_runtime.adapters.outbound.cache_redis.factory import ClusterConfig
    ports=[17301,17302,17303]
    async with AsyncExitStack() as scope:
        proxies=[]
        for port in ports:
            p=Proxy();p.upstream_port=port
            await scope.enter_async_context(p);proxies.append(p)
        mapping={port:p.port for port,p in zip(ports,proxies)}
        for p in proxies:p.port_map=mapping
        if mode=='stale_topology':
            stale={port:proxies[(i+1)%3].port for i,port in enumerate(ports)}
            for p in proxies:p.topology_port_map=stale
        if mode=='init_failure':
            for p in proxies:p.target='CLUSTER';p.drop=99
        if mode=='init_cancel':
            for p in proxies:p.init_gate=asyncio.Event()
        c=build_cache_store(CacheConfig(endpoint_type='cluster',
            cluster=ClusterConfig(nodes=[f'127.0.0.1:{proxies[0].port}'],timeout_ms=1000),
            retry=RetryPolicy(max_attempts=3 if mode in ('hincrby_no_retry','eval_no_retry') else 1)))
        key='feat003-pr1159:'+uuid4().hex
        raw=RedisCluster(startup_nodes=[ClusterNode('127.0.0.1',17301)],decode_responses=False)
        try:
            await asyncio.sleep(0)
            assert sum(sum(p.counts.values()) for p in proxies)==0  # lazy connection
            if mode=='init_failure':
                with pytest.raises(Exception):await asyncio.wait_for(c.get(key),10)
                for p in proxies:p.drop=0
            if mode=='init_cancel':
                pending=asyncio.create_task(c.get(key))
                try:
                    await asyncio.wait_for(proxies[0].init_arrived.wait(),5)
                    pending.cancel()
                    with pytest.raises(asyncio.CancelledError):await pending
                finally:
                    if not pending.done():pending.cancel()
                    await asyncio.gather(pending,return_exceptions=True)
                    for p in proxies:p.init_gate.set()
            assert await asyncio.wait_for(c.get(key),10) is None
            if mode=='stale_topology':
                assert sum(p.redirections for p in proxies)>0
            if mode.endswith('_no_retry'):
                name=mode.removesuffix('_no_retry')
                calls={'get':lambda:c.get(key),'hincrby':lambda:c.hincrby(key,'n',1,ttl_s=30),
                       'eval':lambda:c.eval("local n=redis.call('INCR',KEYS[1]);redis.call('EXPIRE',KEYS[1],30);return n",[key])}
                command='GET' if name=='get' else 'EVAL'
                before=sum(p.counts[command] for p in proxies)
                for p in proxies:p.target='CLUSTER_DATA';p.drop=99
                with pytest.raises(Exception) as caught:await asyncio.wait_for(calls[name](),10)
                assert type(caught.value).__name__=='RedisUnavailableError'
                assert sum(p.counts[command] for p in proxies)-before==1
                if name=='hincrby':assert await raw.hget(key,'n')==b'1'
                if name=='eval':assert await raw.get(key)==b'1'
                for p in proxies:p.drop=0
            else:
                assert await c.setnx(key,b'recovered',ttl_s=30)
                assert await c.get(key)==b'recovered'
            assert key not in caplog.text
            print('boundary',mode,'counts',[dict(p.counts) for p in proxies],
                  'moved',sum(p.redirections for p in proxies))
        finally:
            await asyncio.wait_for(c.aclose(),5)
            await raw.delete(key);await raw.aclose()
