"""Deployed timeout fixture. Every process publishes an external entry record."""
import json, os, time, urllib.request, subprocess, sys
payload=json.loads(os.environ['SKILL_INPUT'])
args=payload['arguments']
def record():
    event={'run_id':args['run_id'],'marker':args['marker'],'phase':'result_script','event':'entered','pid':os.getpid(),'ppid':os.getppid()}
    request=urllib.request.Request(os.environ['ACCEPTANCE_EVIDENCE_URL'],data=json.dumps(event).encode(),headers={'Content-Type':'application/json','token':os.environ['ACCEPTANCE_EVIDENCE_TOKEN']})
    with urllib.request.build_opener(urllib.request.ProxyHandler({})).open(request,timeout=1) as response: response.read()
record()
child=subprocess.Popen([sys.executable,"-c",'"""Deployed timeout fixture. Every process publishes an external entry record."""\nimport json, os, time, urllib.request, subprocess, sys\npayload=json.loads(os.environ[\'SKILL_INPUT\'])\nargs=payload[\'arguments\']\ndef record():\n    event={\'run_id\':args[\'run_id\'],\'marker\':args[\'marker\'],\'phase\':\'result_script\',\'event\':\'entered\',\'pid\':os.getpid(),\'ppid\':os.getppid()}\n    request=urllib.request.Request(os.environ[\'ACCEPTANCE_EVIDENCE_URL\'],data=json.dumps(event).encode(),headers={\'Content-Type\':\'application/json\',\'token\':os.environ[\'ACCEPTANCE_EVIDENCE_TOKEN\']})\n    with urllib.request.build_opener(urllib.request.ProxyHandler({})).open(request,timeout=1) as response: response.read()\nrecord()\ntime.sleep(10)\nrecord()\n'])
child.wait()
