"""External Linux process observer; records selected identity, never full environment or command."""
import argparse
import hashlib
import json
import pathlib
import time

parser = argparse.ArgumentParser()
parser.add_argument("--business-port", required=True)
parser.add_argument("--output", required=True)
parser.add_argument("--proc-root", default="/proc")
options = parser.parse_args()
seen = set()
with open(options.output, "a", encoding="utf-8", buffering=1) as output:
    while True:
        for proc in pathlib.Path(options.proc_root).iterdir():
            if not proc.name.isdecimal():
                continue
            try:
                exe = str((proc / "exe").readlink())
                if "python" not in exe.lower():
                    continue
                command = (proc / "cmdline").read_bytes().split(b"\0")
                # PATH resolution may probe the interpreter with --version.
                # It inherits the execution environment but runs no business script.
                if [part for part in command[1:] if part] == [b"--version"]:
                    continue
                # jiuwenbox's Python supervisor inherits SKILL_INPUT too; it is not the script.
                if b"-m" in command[:3] and b"jiuwenbox.supervisor.main" in command[:4]:
                    continue
                environment = dict(item.split(b"=", 1) for item in (proc / "environ").read_bytes().split(b"\0") if b"=" in item)
                endpoint = environment.get(b"ACCEPTANCE_EVIDENCE_URL", b"").decode()
                if f":{options.business_port}/acceptance/scripts/events" not in endpoint:
                    continue
                payload = json.loads(environment.get(b"SKILL_INPUT", b"{}"))
                run_id = payload.get("arguments", {}).get("run_id")
                if not isinstance(run_id, str):
                    continue
                stat = (proc / "stat").read_text()
                start_ticks = stat[stat.rindex(")") + 2:].split()[19]
                identity = (proc.name, start_ticks)
                if identity in seen:
                    continue
                ancestors = []
                parent = int(stat[stat.rindex(")") + 2:].split()[1])
                while parent > 0 and parent not in ancestors:
                    ancestors.append(parent)
                    parent_stat = (pathlib.Path(options.proc_root) / str(parent) / "stat").read_text()
                    parent = int(parent_stat[parent_stat.rindex(")") + 2:].split()[1])
                entry = {"run_id": run_id, "pid": int(proc.name), "start_ticks": start_ticks,
                         "ancestor_pids": ancestors,
                         "executable": exe, "observed_ns": time.time_ns(),
                         "pid_namespace": str((proc / "ns/pid").readlink()),
                         "uts_namespace": str((proc / "ns/uts").readlink()),
                         "cgroup": (proc / "cgroup").read_text(),
                         "status": "\n".join(line for line in (proc / "status").read_text().splitlines()
                                             if line.startswith(("Name:", "PPid:", "NSpid:"))),
                         "command_sha256": hashlib.sha256((proc / "cmdline").read_bytes()).hexdigest()}
                output.write(json.dumps(entry, ensure_ascii=False) + "\n")
                seen.add(identity)
            except (OSError, ValueError, KeyError):
                continue
        time.sleep(0.01)
