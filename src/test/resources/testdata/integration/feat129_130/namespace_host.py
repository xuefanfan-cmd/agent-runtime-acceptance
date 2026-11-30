"""PID-namespace init and independent recovery supervisor for the A65 fixture."""
import json
import os
import pathlib
import signal
import subprocess
import sys
import time
from seccomp_termination_fault import TerminationFault

root = pathlib.Path(sys.argv[1])
config = json.load(sys.stdin)
if os.getpid() != 1 or os.readlink("/proc/self/ns/pid") == config["hostNamespace"]:
    raise RuntimeError("dedicated PID namespace is required")
env = dict(config["environment"])
env.update(PATH="/usr/local/bin:/usr/bin:/bin", HOME=str(root), LANG="C.UTF-8")
env["ACCEPTANCE_FAULT_ROOT"] = str(root)

def identity(pid):
    try:
        value = pathlib.Path(f"/proc/{pid}/stat").read_text().rsplit(")", 1)[1].split()
        return value[0], int(value[19])
    except FileNotFoundError:
        return None

with (root / "stdout.log").open("w") as output:
    fault = TerminationFault(root)
    child = subprocess.Popen(config["command"], env=env, stdout=output, stderr=subprocess.STDOUT,
                             preexec_fn=fault.install, pass_fds=(fault.child.fileno(),))
    fault.start(child.pid)
    (root / "namespace.json").write_text(json.dumps({"init": os.getpid(), "jvm": child.pid,
        "pid_namespace": os.readlink("/proc/self/ns/pid"), "jvm_start_ticks": identity(child.pid)[1]}))
    (root / "jvm-pid").write_text(str(child.pid))
    deadline = time.monotonic() + 240
    recovered = False
    try:
        while child.poll() is None and time.monotonic() < deadline and not (root / "stop").exists():
            registry = root / "kill-registry"
            if registry.exists() and not recovered:
                owner, pid, ticks, expiry = map(int, registry.read_text().split())
                if owner != child.pid or pid <= 1:
                    raise RuntimeError("registry outside this JVM")
                state = identity(pid)
                with (root / "script-survival.jsonl").open("a") as audit:
                    audit.write(json.dumps({"pid": pid, "start_ticks": ticks, "observed": state,
                                           "monotonic_ns": time.monotonic_ns()}) + "\n")
                if time.monotonic_ns() >= expiry:
                    if state and state[1] == ticks and state[0] != "Z":
                        os.kill(pid, signal.SIGKILL)
                    recovered = True
                    (root / "recovery.json").write_text(json.dumps({"pid": pid, "start_ticks": ticks,
                        "monotonic_ns": time.monotonic_ns(), "method": "independent-supervisor"}))
            time.sleep(.1)
    finally:
        # Namespace PID 1 owns only this dedicated JVM and its descendants.
        # Stop the namespace even on startup/assertion failure; it cannot address host processes.
        for entry in pathlib.Path("/proc").iterdir():
            if entry.name.isdigit() and int(entry.name) > 1:
                try:
                    os.kill(int(entry.name), signal.SIGKILL)
                except ProcessLookupError:
                    pass
        child.wait(timeout=5)
        fault.close()
        while True:
            try:
                pid, _ = os.waitpid(-1, os.WNOHANG)
                if pid == 0:
                    break
            except ChildProcessError:
                break
        (root / "closed.json").write_text(json.dumps({"closed": True}))
