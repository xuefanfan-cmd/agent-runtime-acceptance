"""Transparent RocketMQ JSON remoting proxy for owned caller send windows.

Only nameserver routing addresses are rewritten. Broker responses, authorization,
business payloads and verdicts are never fabricated. Held frames stay in memory.
"""
import json
import socket
import socketserver
import struct
import threading
import time

MAX_FRAME=16*1024*1024


def read_exact(stream, count):
    data=bytearray()
    while len(data)<count:
        block=stream.recv(count-len(data))
        if not block:raise EOFError()
        data.extend(block)
    return bytes(data)


def read_frame(stream):
    length=struct.unpack('>I',read_exact(stream,4))[0]
    if not 4<=length<=MAX_FRAME:raise ValueError('Invalid RocketMQ frame length')
    return read_exact(stream,length)


def decode(frame):
    marker=struct.unpack('>I',frame[:4])[0]
    length=marker & 0xffffff
    if marker>>24 != 0 or length>len(frame)-4:
        raise ValueError('Only documented RocketMQ JSON remoting serialization supported')
    return json.loads(frame[4:4+length]),frame[4+length:]


def encode(header,body):
    data=json.dumps(header,separators=(',',':')).encode()
    return struct.pack('>I',len(data))+data+body


def send_frame(stream,frame):
    stream.sendall(struct.pack('>I',len(frame))+frame)


def request_facts(header):
    if header.get('code') not in {10,310}:return None
    ext=header.get('extFields') or {}
    props=ext.get('properties',ext.get('i',''))
    fields={}
    for entry in props.split('\x02'):
        key,sep,value=entry.partition('\x01')
        if sep:fields[key]=value
    try:
        payload=json.loads(fields.get('inlinePayload','{}'))
        metadata=payload.get('params',{}).get('metadata',{})
    except (ValueError,AttributeError):metadata={}
    # Never retain credentials or business bodies in diagnostics.
    return {'phase':fields.get('phase'),'targetAgentId':fields.get('targetServiceId'),
        'parentInvocationId':metadata.get('parentInvocationId'),
        'childInvocationId':metadata.get('childInvocationId'),
        'messageId':fields.get('messageId'),'opaque':header.get('opaque')}


class Server(socketserver.ThreadingTCPServer):
    allow_reuse_address=True
    daemon_threads=True


class Barrier:
    def __init__(self, phase, target, outcome):
        if phase not in {'EXEC','DIRECT'} or outcome not in {'UNSENT','UNKNOWN','RETRYABLE','OBSERVE'}:
            raise ValueError('This transport only proves held-unsent, lost ACK, or closed-before-forward')
        self.phase,self.target,self.outcome=phase,target,outcome
        self.lock=threading.Lock()
        self.release=threading.Event()
        self.events=[]
        self.servers=[]
        self.connections=set()
        self.errors=[]
        self.closed=False
        self.expires=time.monotonic()+240

    def start(self):
        owner=self
        for local,upstream,route in ((21976,19876,True),(21911,20911,False),(21909,20909,False)):
            class Handler(socketserver.BaseRequestHandler):
                def handle(handler):
                    owner.handle(handler.request,handler.server.upstream,handler.server.route)
            server=Server(('127.0.0.1',local),Handler)
            server.upstream,server.route=upstream,route
            self.servers.append(server)
            threading.Thread(target=server.serve_forever,daemon=True).start()
        # Watchdog expiry changes only transport availability, never invents a
        # retryable/permanent response. A case must record a missed window.
        def expire():
            self.release.wait(max(0,self.expires-time.monotonic()))
            if not self.release.is_set():
                with self.lock:self.errors.append('BarrierExpired')
                self.release.set()
        threading.Thread(target=expire,daemon=True).start()

    def snapshot(self):
        with self.lock:
            return {'events':[dict(e) for e in self.events], 'errors':list(self.errors)}

    def handle(self, client, port, route):
        remote=None
        try:
            remote=socket.create_connection(('127.0.0.1',port),timeout=5)
            remote.settimeout(None)
            with self.lock:self.connections.update((client,remote))
            pending={}
            send_lock=threading.Lock()
            def responses():
                try:
                    while True:
                        frame=read_frame(remote)
                        header,body=decode(frame)
                        if route and header.get('code')==0 and body:
                            try:
                                result=json.loads(body)
                                if isinstance(result,dict) and 'brokerDatas' in result:
                                    for broker in result['brokerDatas']:
                                        for key,address in broker.get('brokerAddrs',{}).items():
                                            if address!='127.0.0.1:20911':
                                                raise ValueError('Broker route outside owned topology')
                                            broker['brokerAddrs'][key]='127.0.0.1:21911'
                                    frame=encode(header,json.dumps(result,separators=(',',':')).encode())
                            except json.JSONDecodeError:pass
                        with self.lock:witness=pending.get(header.get('opaque'))
                        if witness is not None and self.outcome=='OBSERVE':
                            with self.lock:
                                witness.update(brokerResponseCode=header.get('code'),
                                               ackObservedAtMillis=int(time.time()*1000))
                        if witness is not None and self.outcome=='UNKNOWN':
                            with self.lock:
                                witness.update(ackSuppressed=True,brokerResponseCode=header.get('code'),
                                               ackObservedAtMillis=int(time.time()*1000))
                            continue
                        with send_lock:send_frame(client,frame)
                except (EOFError,OSError):pass
                except Exception as error:
                    with self.lock:self.errors.append(type(error).__name__)
                finally:
                    try:client.shutdown(socket.SHUT_RDWR)
                    except OSError:pass
            response_thread=threading.Thread(target=responses,daemon=True)
            response_thread.start()
            while True:
                frame=read_frame(client)
                header,_=decode(frame)
                facts=None if route else request_facts(header)
                matched=facts and facts['phase']==self.phase and facts['targetAgentId']==self.target
                if matched and not self.release.is_set():
                    witness=dict(facts,hit=True,outcome=self.outcome,forwarded=False,ackSuppressed=False,
                                 receivedAtMillis=int(time.time()*1000))
                    with self.lock:
                        self.events.append(witness)
                        pending[header.get('opaque')]=witness
                    if self.outcome=='RETRYABLE':
                        break  # Definitely no bytes for this frame sent to Broker.
                    if self.outcome=='UNSENT':
                        self.release.wait(max(0,self.expires-time.monotonic()))
                        # Do not send a stale frame from a closed pre-restart client.
                        client.setblocking(False)
                        try:alive=client.recv(1,socket.MSG_PEEK)!=b''
                        except BlockingIOError:alive=True
                        finally:client.setblocking(True)
                        if not alive:break
                    send_frame(remote,frame)
                    with self.lock:witness['forwarded']=True
                else:
                    send_frame(remote,frame)
        except (EOFError,OSError):pass
        except Exception as error:
            with self.lock:self.errors.append(type(error).__name__)
        finally:
            for stream in (client,remote):
                if stream:
                    try:stream.shutdown(socket.SHUT_RDWR)
                    except OSError:pass
                    stream.close()
                    with self.lock:self.connections.discard(stream)

    def close(self):
        if self.closed:return
        self.closed=True
        self.release.set()
        for server in self.servers:
            server.shutdown();server.server_close()
        with self.lock:connections=list(self.connections)
        for stream in connections:
            try:stream.shutdown(socket.SHUT_RDWR)
            except OSError:pass
            stream.close()
