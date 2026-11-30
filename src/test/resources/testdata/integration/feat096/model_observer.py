"""Loopback proxy to the configured real model; only byte-match counters retained."""
from http.server import ThreadingHTTPServer,BaseHTTPRequestHandler
from urllib.request import Request,urlopen
from urllib.error import HTTPError
import threading,urllib.parse

class ModelObserver:
    def __init__(self,base,token):
        self.base=base.rstrip('/');self.tokens=[token.encode(),token.removeprefix('Bearer ').encode()]
        self.requests=0;self.matches=0;self.errors=0;self.lock=threading.Lock()
        owner=self
        class Handler(BaseHTTPRequestHandler):
            protocol_version='HTTP/1.1'
            def log_message(self,*args):pass
            def do_POST(self):
                length=int(self.headers.get('Content-Length','0'))
                if not 0<length<4*1024*1024:self.send_error(413);return
                body=self.rfile.read(length)
                with owner.lock:
                    owner.requests+=1;owner.matches+=int(any(t in body for t in owner.tokens))
                headers={k:v for k,v in self.headers.items() if k.lower() not in {'host','content-length','connection','accept-encoding'}}
                try:
                    try:response=urlopen(Request(owner.base+self.path,data=body,headers=headers),timeout=180)
                    except HTTPError as error:response=error
                    with response:
                        self.send_response(response.status)
                        self.send_header('Content-Type',response.headers.get('Content-Type','application/json'))
                        self.send_header('Connection','close');self.end_headers();self.close_connection=True
                        while block:=response.read1(65536):self.wfile.write(block);self.wfile.flush()
                except (OSError,ValueError):
                    with owner.lock:owner.errors+=1
                    self.close_connection=True
        self.server=ThreadingHTTPServer(('127.0.0.1',18298),Handler)
        self.server.daemon_threads=True
        self.thread=threading.Thread(target=self.server.serve_forever,daemon=True)
    def start(self):self.thread.start()
    def close(self):self.server.shutdown();self.server.server_close();self.tokens.clear()
    def snapshot(self):
        with self.lock:return {'modelRequests':self.requests,'modelTokenMatches':self.matches,'transportErrors':self.errors}
