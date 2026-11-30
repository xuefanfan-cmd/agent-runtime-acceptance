"""Authorized long-running fixture; delayed effect must never occur after timeout."""
import json
import os
import socket
import time
import urllib.request

payload = json.loads(os.environ["SKILL_INPUT"])
args = payload["arguments"]
event = {"run_id": args["run_id"], "marker": args["marker"], "phase": "result_script",
         "event": "entered", "pid": os.getpid(), "hostname": socket.gethostname()}
request = urllib.request.Request(os.environ["ACCEPTANCE_EVIDENCE_URL"], data=json.dumps(event).encode(),
                                 headers={"Content-Type": "application/json", "token": os.environ["ACCEPTANCE_EVIDENCE_TOKEN"]})
with urllib.request.build_opener(urllib.request.ProxyHandler({})).open(request, timeout=1) as response:
    response.read()
time.sleep(10)
with urllib.request.build_opener(urllib.request.ProxyHandler({})).open(request, timeout=1) as response:
    response.read()
print(json.dumps({"success": True}))
