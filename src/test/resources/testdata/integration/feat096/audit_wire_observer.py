"""Transparent PostgreSQL protocol observer: inspect actual audit Bind bytes in memory."""
import socket,socketserver,threading,struct

def exact(sock,n):
    value=bytearray()
    while len(value)<n:
        block=sock.recv(n-len(value))
        if not block:raise EOFError()
        value.extend(block)
    return bytes(value)

class AuditObserver:
    def __init__(self,token):
        self.tokens=[token.encode(),token.removeprefix('Bearer ').encode()]
        self.auditRecords=0;self.auditTokenMatches=0;self.errors=0
        self.lock=threading.Lock();self.sockets=set()
        owner=self
        class Server(socketserver.ThreadingTCPServer):
            allow_reuse_address=True;daemon_threads=True
        class Handler(socketserver.BaseRequestHandler):
            def handle(self):owner.handle(self.request)
        self.server=Server(('127.0.0.1',15497),Handler)
        self.thread=threading.Thread(target=self.server.serve_forever,daemon=True)
    def start(self):self.thread.start()
    def handle(self,client):
        upstream=None;statements={}
        try:
            upstream=socket.create_connection(('127.0.0.1',15496),timeout=5);upstream.settimeout(None)
            with self.lock:self.sockets.update((client,upstream))
            # Explicitly preserve server SSL negotiation; fixture DB must decline
            # TLS to inspect the standard protocol without impersonating a server.
            length=struct.unpack('>I',exact(client,4))[0];body=exact(client,length-4)
            if length==8 and struct.unpack('>I',body)[0]==80877103:
                upstream.sendall(struct.pack('>I',length)+body);answer=exact(upstream,1);client.sendall(answer)
                if answer!=b'N':raise ValueError('Encrypted database observation unavailable')
                length=struct.unpack('>I',exact(client,4))[0];body=exact(client,length-4)
            upstream.sendall(struct.pack('>I',length)+body)
            def replies():
                try:
                    while data:=upstream.recv(65536):client.sendall(data)
                except OSError:pass
            threading.Thread(target=replies,daemon=True).start()
            while True:
                kind=exact(client,1);size=struct.unpack('>I',exact(client,4))[0]
                if not 4<=size<=16*1024*1024:raise ValueError('Invalid PostgreSQL frame')
                body=exact(client,size-4);audit=False
                if kind==b'P':
                    statement,_,rest=body.partition(b'\0');query,_,_=rest.partition(b'\0')
                    statements[statement]=b'insert into authz_audit' in query.lower()
                elif kind==b'B':
                    _,_,rest=body.partition(b'\0');statement,_,_=rest.partition(b'\0')
                    audit=statements.get(statement,False)
                elif kind==b'Q':audit=b'insert into authz_audit' in body.lower()
                if audit:
                    with self.lock:
                        self.auditRecords+=1;self.auditTokenMatches+=int(any(t in body for t in self.tokens))
                upstream.sendall(kind+struct.pack('>I',size)+body)
        except (EOFError,OSError):pass
        except Exception:
            with self.lock:self.errors+=1
        finally:
            for sock in (client,upstream):
                if sock:
                    with self.lock:self.sockets.discard(sock)
                    try:sock.shutdown(socket.SHUT_RDWR)
                    except OSError:pass
                    sock.close()
    def snapshot(self):
        with self.lock:return {'auditRecords':self.auditRecords,'auditTokenMatches':self.auditTokenMatches,'protocolErrors':self.errors}
    def close(self):
        self.server.shutdown();self.server.server_close()
        with self.lock:sockets=list(self.sockets)
        for sock in sockets:
            try:sock.shutdown(socket.SHUT_RDWR)
            except OSError:pass
        self.tokens.clear()
