"""Deployed test business code. No shared-file state; evidence is held by the mock service."""
import json
import os
import socket
import platform
import time
import urllib.request

payload = json.loads(os.environ["SKILL_INPUT"])
args = payload["arguments"]
event = {"run_id": args["run_id"], "marker": args["marker"], "phase": "before_script",
         "event": "entered", "execution_id": payload.get("execution_id", ""),
         "hostname": socket.gethostname(), "pid": os.getpid()}
event.update(session_env=os.environ["ACCEPTANCE_SESSION_MARK"], python_version=platform.python_version(), python_executable=__import__("sys").executable)
request = urllib.request.Request(os.environ["ACCEPTANCE_EVIDENCE_URL"],
                                 data=json.dumps(event).encode(),
                                 headers={"Content-Type": "application/json",
                                          "token": os.environ["ACCEPTANCE_EVIDENCE_TOKEN"]})
with urllib.request.build_opener(urllib.request.ProxyHandler({})).open(request, timeout=1) as response:
    response.read()
case = args["before_case"]
if case == "error":
    raise RuntimeError("SYNTHETIC_BEFORE_FAILURE")
elif case == "delay":
    started = time.monotonic()
    time.sleep(2)
    event.update(event="delay_completed", elapsed_ms=int((time.monotonic() - started) * 1000))
    request.data = json.dumps(event).encode()
    with urllib.request.build_opener(urllib.request.ProxyHandler({})).open(request, timeout=1) as response:
        response.read()
elif case == "timeout":
    time.sleep(10)
print(json.dumps({"allow": case != "deny"}))
