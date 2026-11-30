"""Deployed timeout fixture. Every process publishes an external entry record."""
import json, os, time, urllib.request, subprocess, sys
payload=json.loads(os.environ['SKILL_INPUT'])
args=payload['arguments']
def record():
    event={'run_id':args['run_id'],'marker':args['marker'],'phase':'result_script','event':'entered','pid':os.getpid(),'ppid':os.getppid()}
    request=urllib.request.Request(os.environ['ACCEPTANCE_EVIDENCE_URL'],data=json.dumps(event).encode(),headers={'Content-Type':'application/json','token':os.environ['ACCEPTANCE_EVIDENCE_TOKEN']})
    with urllib.request.build_opener(urllib.request.ProxyHandler({})).open(request,timeout=1) as response: response.read()
record()
start=time.monotonic()
while time.monotonic()-start<10:
    print(' ',end='',flush=True)
    time.sleep(.02)
record()
