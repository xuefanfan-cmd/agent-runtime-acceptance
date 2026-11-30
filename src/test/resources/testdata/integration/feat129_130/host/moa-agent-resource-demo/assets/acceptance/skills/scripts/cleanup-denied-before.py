import json
import os
import pathlib
import time

request = json.loads(os.environ["SKILL_INPUT"])
root = pathlib.Path(os.environ["ACCEPTANCE_FAULT_ROOT"])
owner = int((root / "jvm-pid").read_text())
pid = os.getpid()
ticks = int(pathlib.Path("/proc/self/stat").read_text().rsplit(")", 1)[1].split()[19])
started = time.monotonic_ns()
(root / "script-start.json").write_text(json.dumps({"pid": pid, "start_ticks": ticks,
    "started_ns": started, "pid_namespace": os.readlink("/proc/self/ns/pid")}))
temporary = root / "kill-registry.tmp"
temporary.write_text(f"{owner} {pid} {ticks} {started + 20_000_000_000}")
temporary.replace(root / "kill-registry")
time.sleep(60)
print('{"allow":true}')
