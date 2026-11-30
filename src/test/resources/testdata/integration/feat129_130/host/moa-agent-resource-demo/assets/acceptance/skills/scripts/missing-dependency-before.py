"""Deployed test business code. No shared-file state; evidence is held by the mock service."""
import json
import os
import socket
import time
import urllib.request

payload = json.loads(os.environ["SKILL_INPUT"])
args = payload["arguments"]
event = {"run_id": args["run_id"], "marker": args["marker"], "phase": "before_script",
         "event": "entered", "execution_id": payload.get("execution_id", ""),
         "hostname": socket.gethostname(), "pid": os.getpid()}
request = urllib.request.Request(os.environ["ACCEPTANCE_EVIDENCE_URL"],
                                 data=json.dumps(event).encode(),
                                 headers={"Content-Type": "application/json",
                                          "token": os.environ["ACCEPTANCE_EVIDENCE_TOKEN"]})
with urllib.request.build_opener(urllib.request.ProxyHandler({})).open(request, timeout=1) as response:
    response.read()
time.sleep(0.3)
import moa_acceptance_module_that_does_not_exist
case = args["before_case"]
if case == "timeout":
    time.sleep(10)
print(json.dumps({"allow": case != "deny"}))
