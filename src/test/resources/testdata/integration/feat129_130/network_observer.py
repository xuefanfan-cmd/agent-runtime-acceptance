"""Bounded external syscall observer; persist destinations and executable paths only."""
import argparse
import json
import pathlib
import re
import signal
import subprocess
import threading
import time

parser = argparse.ArgumentParser()
parser.add_argument("--config", required=True)
options = parser.parse_args()
config_path = pathlib.Path(options.config)
config = json.loads(config_path.read_text())
root = config_path.parent
targets = list(config["pids"])
# Attach existing gateway workers as well as future children; never enumerate unrelated JVMs.
def children(pid):
    try:
        return [int(x) for x in pathlib.Path(f"/proc/{pid}/task/{pid}/children").read_text().split()]
    except OSError:
        return []
for pid in targets:
    for child in children(pid):
        if child not in targets:
            targets.append(child)
command = [config["strace"], "-f", "-qq", "-s", "4096", "-e", "trace=connect,execve,execveat"]
for pid in targets:
    command += ["-p", str(pid)]
process = subprocess.Popen(command, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE, text=True)
def collect():
    with (root / "network-audit.jsonl").open("w", buffering=1) as output:
        for line in process.stderr:
            executable = re.search(r'execve\("([^"\n]+)"', line)
            if executable:
                output.write(json.dumps({"kind": "exec", "executable": executable[1]}) + "\n")
            elif "connect(" in line:
                port = re.search(r'(?:sin_port|sin6_port)=htons\((\d+)\)', line)
                address = re.search(r'(?:inet_addr|inet_pton)\([^"\n]*"([^"\n]+)"', line)
                output.write(json.dumps({"kind": "connect", "port": int(port[1]) if port else None,
                                         "address": address[1] if address else None,
                                         "unix": "AF_UNIX" in line}) + "\n")
            elif "strace:" in line:
                output.write(json.dumps({"kind": "observer-error", "message": line.strip()[:250]}) + "\n")
reader = threading.Thread(target=collect, daemon=True)
reader.start()
try:
    deadline = time.monotonic() + 15
    while time.monotonic() < deadline:
        if process.poll() is not None:
            raise RuntimeError("strace exited before attaching")
        attached = []
        for pid in config["pids"]:
            status = pathlib.Path(f"/proc/{pid}/status").read_text()
            attached.append(bool(re.search(r'TracerPid:\s*[1-9]', status)))
        if all(attached):
            break
        time.sleep(.05)
    else:
        raise RuntimeError("requested targets were not traced")
    (root / "network-audit-ready.json").write_text(json.dumps({"targets": targets, "tracer": process.pid}))
    deadline = time.monotonic() + 45
    while not (root / "network-audit-stop").exists() and time.monotonic() < deadline:
        if process.poll() is not None:
            raise RuntimeError("strace exited during observation")
        time.sleep(.1)
finally:
    if process.poll() is None:
        process.send_signal(signal.SIGINT)
        try:
            process.wait(timeout=5)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait(timeout=5)
    reader.join(timeout=5)
    (root / "network-audit-done.json").write_text(json.dumps({"tracerExit": process.returncode}))
