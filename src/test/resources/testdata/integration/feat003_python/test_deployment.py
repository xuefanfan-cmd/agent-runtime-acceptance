"""Dedicated Redis deployment edge cases; no shared-service mutation."""
import asyncio
import json
import os
from pathlib import Path
import subprocess
import tempfile
from uuid import uuid4
import pytest
import redis.asyncio as redis
from agent_runtime.adapters.outbound.cache_redis.factory import build_cache_store,CacheConfig,StandaloneConfig
from agent_runtime.adapters.outbound.cache_redis.resilient import RetryPolicy
from agent_runtime.adapters.outbound.cache_redis.customer import CustomerRuntimeRedisClient
from agent_runtime.adapters.outbound.cache_redis.standalone import StandaloneRuntimeRedisClient

@pytest.fixture
def dedicated():
    name='feat003-edge-'+uuid4().hex[:10]
    subprocess.run(['docker','run','-d','--name',name,'-p','127.0.0.1::6379','redis:7-alpine',
                    'redis-server','--save','','--appendonly','no'],check=True,capture_output=True)
    try:
        data=json.loads(subprocess.check_output(['docker','inspect',name]))[0]
        yield name,int(data['NetworkSettings']['Ports']['6379/tcp'][0]['HostPort'])
    finally:subprocess.run(['docker','rm','-f',name],check=True,capture_output=True)

async def ready(raw):
    for _ in range(30):
        try:
            if await raw.ping():return
        except (ConnectionError,redis.ConnectionError):pass
        await asyncio.sleep(.1)
    raise TimeoutError('Dedicated Redis readiness timeout')

@pytest.mark.asyncio
async def test_feat003_e6_oom(dedicated):
    """FEAT-003-E6 public contract scenario."""
    _,port=dedicated;raw=redis.Redis(port=port);await ready(raw)
    c=build_cache_store(CacheConfig(standalone=StandaloneConfig(port=port),retry=RetryPolicy(max_attempts=3)))
    try:
        await c.exists('feat003-oom')  # Exclude CLIENT handshake errors from the server error counter.
        await raw.config_set('maxmemory-policy','noeviction')
        await raw.config_set('maxmemory','1')
        before=(await raw.info('stats')).get('total_error_replies',0)
        with pytest.raises(Exception) as caught:await c.set('feat003-oom',b'x',ttl_s=30)
        assert type(caught.value).__name__=='OutOfMemoryError'
        after=(await raw.info('stats')).get('total_error_replies',0)
        assert after-before==1
    finally:await c.aclose();await raw.aclose()

@pytest.mark.asyncio
@pytest.mark.parametrize('password,requires_auth',[
    pytest.param('  feat003-synthetic-password  ',True,id='padded'),
    pytest.param('',False,id='empty'),
    pytest.param(' \t\r\n\u3000',False,id='java-blank'),
    pytest.param('\u00a0',True,id='nbsp'),
    pytest.param('\u2007',True,id='figure-space'),
    pytest.param('\u202f',True,id='narrow-nbsp'),
    pytest.param('\u0085',True,id='nel'),
])
async def test_feat003_b14_password_contract(dedicated,monkeypatch,caplog,password,requires_auth):
    """FEAT-003-B14 public contract scenario."""
    from agent_runtime.bootstrap.cache_wiring import build_cache_if_configured
    _,port=dedicated;raw=redis.Redis(port=port);await ready(raw)
    # A no-password Redis rejects AUTH; successful I/O proves blank credentials
    # were omitted. Nonblank Unicode credentials must authenticate verbatim.
    if requires_auth:await raw.config_set('requirepass',password)
    await raw.aclose()
    for key in list(os.environ):
        if key.startswith(('REDIS_','OPENJIUWEN__')):monkeypatch.delenv(key)
    monkeypatch.setenv('REDIS_HOST','127.0.0.1');monkeypatch.setenv('REDIS_PORT',str(port));monkeypatch.setenv('REDIS_PASSWORD',password)
    c=build_cache_if_configured(())
    try:
        await c.set('feat003-password',b'original-whitespace',ttl_s=30)
        assert await c.get('feat003-password')==b'original-whitespace'
        if requires_auth:
            assert password not in caplog.text
            if password.strip():assert password.strip() not in caplog.text
    finally:await c.aclose()

@pytest.mark.asyncio
@pytest.mark.parametrize('mode',['async','sync','error','sync_error','missing','cancel','both','shutdown_error'])
@pytest.mark.parametrize('adapter',[StandaloneRuntimeRedisClient,CustomerRuntimeRedisClient])
async def test_feat003_e9_close_contract(mode,adapter,caplog):
    """FEAT-003-E9 public contract scenario."""
    closed=[]
    class Async:
        async def aclose(self):closed.append('async')
    class Sync:
        def close(self):closed.append('sync')
    class Error:
        async def aclose(self):
            closed.append('error')
            raise RuntimeError('CLOSE-SECRET-CANARY')
    class SyncError:
        def close(self):
            closed.append('sync_error')
            raise RuntimeError('CLOSE-SECRET-CANARY')
    class Cancel:
        async def aclose(self):
            closed.append('cancel')
            raise asyncio.CancelledError()
    class Both(Error):
        def close(self):closed.append('unexpected-second-close')
    component={'async':Async,'sync':Sync,'error':Error,'sync_error':SyncError,
               'missing':object,'cancel':Cancel,'both':Both,'shutdown_error':Error}[mode]()
    client=adapter(component)
    if mode=='cancel':
        with pytest.raises(asyncio.CancelledError):await client.aclose()
    elif mode=='shutdown_error':
        original=ValueError('original-shutdown-reason')
        with pytest.raises(ValueError) as caught:
            try:raise original
            finally:
                await client.aclose()
                closed.append('later-hook')
        assert caught.value is original
    else:await client.aclose()
    expected=[] if mode=='missing' else ['error','later-hook'] if mode=='shutdown_error' else ['error'] if mode=='both' else [mode]
    assert closed==expected
    assert 'CLOSE-SECRET-CANARY' not in caplog.text
    if mode in ('error','sync_error','both','shutdown_error'):
        assert 'RuntimeError' in caplog.text
        assert all(record.exc_info is None for record in caplog.records)


@pytest.mark.asyncio
@pytest.mark.parametrize('mode',['decrypt-failure','authentication-failure','decrypt-success'])
async def test_feat003_e7_credentials(mode,dedicated,tmp_path,caplog):
    """FEAT-003-E7 public contract scenario."""
    import traceback
    import yaml
    from agent_runtime.bootstrap.cache_wiring import build_cache_if_configured
    from agent_runtime.bootstrap.config.loader import ConfigSource,SourceKind
    _,port=dedicated;raw=redis.Redis(port=port);await ready(raw)
    password='  synthetic-plain-'+uuid4().hex+'  '
    cipher='synthetic-cipher-'+uuid4().hex
    token='synthetic-token-'+uuid4().hex
    await raw.config_set('requirepass',password);await raw.aclose()
    file=tmp_path/'application.yml'
    file.write_text(yaml.safe_dump({'openjiuwen':{'service':{'middleware':{
        'redis':{'named':{'host':'127.0.0.1','port':port,'encrypted-password':cipher}},
        'checkpointer':{'redis-ref':'named'}}}}}))
    scenes=[]
    class Decryptor:
        def decrypt(self,ciphertext,*,scene):
            assert ciphertext==cipher
            scenes.append(scene)
            if mode=='decrypt-failure':raise RuntimeError(cipher+' '+password+' '+token)
            return password if mode=='decrypt-success' else token
    cache=None;exposed=''
    try:
        if mode=='decrypt-failure':
            with pytest.raises(ValueError) as caught:
                build_cache_if_configured((ConfigSource(SourceKind.FILE,str(file)),),decryptor=Decryptor())
            exposed=''.join(traceback.format_exception(caught.value))
        else:
            cache=build_cache_if_configured((ConfigSource(SourceKind.FILE,str(file)),),decryptor=Decryptor())
            if mode=='authentication-failure':
                with pytest.raises(Exception) as caught:await cache.get('synthetic-auth-check')
                exposed=''.join(traceback.format_exception(caught.value))
            else:
                await cache.set('synthetic-auth-check',b'authenticated',ttl_s=30)
                assert await cache.get('synthetic-auth-check')==b'authenticated'
        assert scenes==['redis_password']
        exposed+=caplog.text
        for canary in (password,password.strip(),cipher,token):assert canary not in exposed
    finally:
        if cache is not None:await cache.aclose()


@pytest.mark.asyncio
@pytest.mark.parametrize('outcome',['release','timeout'])
async def test_feat003_f4(outcome,dedicated):
    """FEAT-003-F4: User-confirmed L2 9.3: 64 connections, at most 5s pool wait.

    Hold actual Redis GET replies at an external socket proxy; do not inspect
    pool internals. Socket timeout is longer than pool wait to isolate the latter.
    """
    from test_faults import frame
    _,port=dedicated
    raw=redis.Redis(port=port);await ready(raw);await raw.aclose()
    gates=[];handlers=set();writers=set();arrived=asyncio.Queue()
    async def relay(reader,writer):
        handler=asyncio.current_task();handlers.add(handler);writers.add(writer)
        upstream=None
        try:
            source,upstream=await asyncio.open_connection('127.0.0.1',port)
            writers.add(upstream)
            while True:
                request,parts=await frame(reader)
                upstream.write(request);await upstream.drain()
                response,_=await frame(source)
                if parts[0].upper()==b'GET':
                    index=len(gates);gate=asyncio.Event();gates.append(gate)
                    await arrived.put(index)
                    if index<64:await gate.wait()
                writer.write(response);await writer.drain()
        except (EOFError,ConnectionError,asyncio.IncompleteReadError):pass
        finally:
            for stream in (writer,upstream):
                if stream:stream.close();writers.discard(stream)
            handlers.discard(handler)
    server=await asyncio.start_server(relay,'127.0.0.1',0)
    proxy_port=server.sockets[0].getsockname()[1]
    cache=build_cache_store(CacheConfig(standalone=StandaloneConfig(
        host='127.0.0.1',port=proxy_port,timeout_ms=20000)))
    requests=[];extra=None
    try:
        requests=[asyncio.create_task(cache.get('feat003-pool-'+uuid4().hex)) for _ in range(64)]
        for _ in range(64):await asyncio.wait_for(arrived.get(),10)
        assert len(gates)==64 and not any(task.done() for task in requests)
        started=asyncio.get_running_loop().time()
        extra=asyncio.create_task(cache.get('feat003-pool-overflow-'+uuid4().hex))
        # Timed observation: the 65th request must queue, not open a connection
        # or fail immediately. Existing 64 reads are held throughout.
        done,_=await asyncio.wait({extra},timeout=1)
        assert not done and len(gates)==64
        if outcome=='release':
            gates[0].set()
            assert await asyncio.wait_for(extra,3) is None
            elapsed=asyncio.get_running_loop().time()-started
            assert len(gates)==65 and elapsed<5
        else:
            with pytest.raises(Exception) as caught:await asyncio.wait_for(extra,6)
            elapsed=asyncio.get_running_loop().time()-started
            assert type(caught.value).__name__=='RedisUnavailableError'
            # 0.5s is measurement/scheduling tolerance, not a new pool setting.
            assert 4.8<=elapsed<=5.5
            assert len(gates)==64
        print(json.dumps({'scenario':outcome,'occupied_connections':64,
                          'get_requests_reached_server':len(gates),'elapsed_seconds':elapsed}))
    finally:
        for gate in gates:gate.set()
        pending=requests+([extra] if extra else [])
        for task in pending:
            if not task.done():task.cancel()
        await asyncio.gather(*pending,return_exceptions=True)
        await cache.aclose()
        server.close()
        for writer in list(writers):writer.close()
        active=list(handlers)
        for task in active:task.cancel()
        await asyncio.gather(*active,return_exceptions=True)
        await server.wait_closed()
