"""Transparent real sandbox proxy; records metadata only, never code or env values."""
import argparse
import hashlib
import http.server
import json
import pathlib
import re
import threading
import time
import urllib.error
import urllib.request

p = argparse.ArgumentParser()
p.add_argument('--port', type=int, required=True)
p.add_argument('--upstream', required=True)
p.add_argument('--evidence', required=True)
p.add_argument('--delay', type=float, default=0)
a = p.parse_args()
lock = threading.Lock()
opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))

def record(data):
    with lock, pathlib.Path(a.evidence).open('a', encoding='utf-8') as f:
        f.write(json.dumps(data) + '\n')

class Handler(http.server.BaseHTTPRequestHandler):
    protocol_version = 'HTTP/1.1'
    def log_message(self, *_):
        pass

    def do_GET(self):
        self.forward()

    def do_POST(self):
        self.forward()

    def do_DELETE(self):
        self.forward()

    def do_PUT(self):
        self.forward()

    def forward(self):
        if self.path == '/proxy-health':
            result = b'{"status":"UP"}'
            self.send_response(200); self.send_header('Content-Length', str(len(result)))
            self.end_headers(); self.wfile.write(result); return
        body = self.rfile.read(int(self.headers.get('Content-Length', 0)))
        event = {'path': self.path, 'method': self.command, 'started_ns': time.monotonic_ns()}
        is_exec = self.path.endswith('/exec') and self.command == 'POST'
        if is_exec:
            payload = json.loads(body)
            event['timeout_seconds'] = payload.get('timeout_seconds')
            event['request_sha256'] = hashlib.sha256(body).hexdigest()
            env=payload.get('env') or {}
            try:
                skill=json.loads(env.get('SKILL_INPUT','{}'))
                args=skill.get('arguments') or {}
                for key,value in [('run_id',args.get('run_id')),('execution_id',skill.get('execution_id'))]:
                    if isinstance(value,str) and re.fullmatch(r'[A-Za-z0-9_:-]{1,200}',value):
                        event[key]=value
            except (TypeError,ValueError):
                pass
        headers = {k: v for k, v in self.headers.items() if k.lower() not in ('host', 'connection', 'content-length', 'accept-encoding')}
        headers['Accept-Encoding']='identity'
        req = urllib.request.Request(a.upstream+self.path, data=body if body else None, headers=headers, method=self.command)
        try:
            response = opener.open(req, timeout=150)
        except urllib.error.HTTPError as e:
            response = e
        except (OSError, urllib.error.URLError) as e:
            event.update(upstream_error=type(e).__name__, ended_ns=time.monotonic_ns()); record(event)
            self.send_error(502); return
        with response:
            result = response.read(); status = response.status
            if response.headers.get('Content-Encoding','').lower()=='gzip':
                import gzip
                result=gzip.decompress(result)
            event.update(upstream_complete_ns=time.monotonic_ns(), status=status,
                         response_sha256=hashlib.sha256(result).hexdigest())
            if is_exec:
                try:
                    data=json.loads(result)
                    # Only scalar status fields; stdout/stderr and arbitrary nested content are excluded.
                    for key in ('code','exit_code','exitCode','success','timed_out','timeout'):
                        if isinstance(data.get(key), (int,bool)):
                            event[key]=data[key]
                except (ValueError, TypeError):
                    pass
            event['delay_seconds'] = a.delay if is_exec else 0
            record(dict(event, phase='upstream-completed'))
            if is_exec and a.delay:
                time.sleep(a.delay)
            try:
                self.send_response(status)
                self.send_header('Content-Type', response.headers.get('Content-Type','application/json'))
                self.send_header('Content-Length', str(len(result)))
                self.end_headers(); self.wfile.write(result)
                event['client_delivery'] = 'sent'
            except (BrokenPipeError, ConnectionResetError):
                event['client_delivery'] = 'disconnected'
            event.update(phase='delivery', ended_ns=time.monotonic_ns()); record(event)

http.server.ThreadingHTTPServer(('127.0.0.1', a.port), Handler).serve_forever()
