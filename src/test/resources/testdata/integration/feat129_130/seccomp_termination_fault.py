"""Linux x86_64 seccomp user notifications, scoped to one registered script identity."""
import array
import ctypes as c
import errno
import fcntl
import json
import os
import pathlib
import select
import socket
import threading
import time

class Filter(c.Structure):
    _fields_ = [("code", c.c_ushort), ("jt", c.c_ubyte), ("jf", c.c_ubyte), ("k", c.c_uint)]
class Program(c.Structure):
    _fields_ = [("len", c.c_ushort), ("filter", c.POINTER(Filter))]
class Data(c.Structure):
    _fields_ = [("nr", c.c_int), ("arch", c.c_uint), ("ip", c.c_ulonglong), ("args", c.c_ulonglong * 6)]
class Notification(c.Structure):
    _fields_ = [("id", c.c_ulonglong), ("pid", c.c_uint), ("flags", c.c_uint), ("data", Data)]
class Response(c.Structure):
    _fields_ = [("id", c.c_ulonglong), ("val", c.c_longlong), ("error", c.c_int), ("flags", c.c_uint)]

class TerminationFault:
    def __init__(self, root):
        self.root = root
        self.parent, self.child = socket.socketpair()
        self.parent.settimeout(10)
        self.listener = None
        self.stopped = threading.Event()
        self.thread = None

    def install(self):
        # Called only in the dedicated child before exec; all JVM threads inherit the filter.
        libc = c.CDLL(None, use_errno=True)
        code = [Filter(0x20, 0, 0, 4), Filter(0x15, 1, 0, 0xC000003E),
                Filter(0x06, 0, 0, 0x80000000), Filter(0x20, 0, 0, 0)]
        for number in (62, 200, 234, 424):  # kill, tkill, tgkill, pidfd_send_signal
            code += [Filter(0x15, 0, 1, number), Filter(0x06, 0, 0, 0x7FC00000)]
        code.append(Filter(0x06, 0, 0, 0x7FFF0000))
        instructions = (Filter * len(code))(*code)
        program = Program(len(code), instructions)
        if libc.prctl(38, 1, 0, 0, 0) != 0:
            os.write(2, f"no_new_privs errno={c.get_errno()}\n".encode())
            os._exit(121)
        fd = libc.syscall(317, 1, 8, c.byref(program))
        if fd < 0:
            os.write(2, f"seccomp listener errno={c.get_errno()}\n".encode())
            os._exit(122)
        self.child.sendmsg([b"ready"], [(socket.SOL_SOCKET, socket.SCM_RIGHTS, array.array("i", [fd]))])
        os.close(fd)

    def start(self, owner):
        self.owner = owner
        self.child.close()
        _, ancillary, _, _ = self.parent.recvmsg(32, socket.CMSG_SPACE(4))
        fds = array.array("i")
        for level, kind, value in ancillary:
            if level == socket.SOL_SOCKET and kind == socket.SCM_RIGHTS:
                fds.frombytes(value[:4])
        if len(fds) != 1:
            raise RuntimeError("seccomp listener missing")
        self.listener = fds[0]
        self.thread = threading.Thread(target=self.observe, daemon=True)
        self.thread.start()
        (self.root / "seccomp-ready.json").write_text(json.dumps({"owner": owner,
            "syscalls": ["kill", "tkill", "tgkill", "pidfd_send_signal"], "mechanism": "seccomp-user-notification"}))

    def target(self, notice):
        args, number = notice.data.args, notice.data.nr
        pid, sig = int(args[0]), int(args[1])
        if number == 234:
            pid, sig = int(args[1]), int(args[2])
        elif number == 424:
            info = pathlib.Path(f"/proc/{notice.pid}/fdinfo/{args[0]}").read_text()
            pid = int(next(line.split()[1] for line in info.splitlines() if line.startswith("Pid:")))
        return pid, sig

    def observe(self):
        try:
            while not self.stopped.is_set():
                if not select.select([self.listener], [], [], .1)[0]:
                    continue
                raw = bytearray(c.sizeof(Notification))
                try:
                    fcntl.ioctl(self.listener, 0xC0502100, raw, True)
                except OSError as error:
                    if error.errno == errno.ENOENT:
                        continue
                    raise
                notice = Notification.from_buffer_copy(raw)
                response = Response(notice.id, 0, 0, 1)  # CONTINUE unchanged syscall
                registry = self.root / "kill-registry"
                if registry.exists():
                    owner, registered, ticks, expiry = map(int, registry.read_text().split())
                    try:
                        status = pathlib.Path(f"/proc/{notice.pid}/status").read_text()
                        caller = int(next(line.split()[1] for line in status.splitlines() if line.startswith("Tgid:")))
                        pid, sig = self.target(notice)
                        stat = pathlib.Path(f"/proc/{pid}/stat").read_text().rsplit(")", 1)[1].split()
                        if (caller == owner == self.owner and pid == registered and pid > 1 and
                                int(stat[19]) == ticks and int(stat[1]) == owner and
                                sig in (9, 15) and time.monotonic_ns() < expiry):
                            response = Response(notice.id, 0, -errno.EPERM, 0)
                            with (self.root / "kill-denials.jsonl").open("a") as audit:
                                audit.write(json.dumps({"caller": caller, "pid": pid, "start_ticks": ticks,
                                    "signal": sig, "errno": errno.EPERM, "syscall": notice.data.nr,
                                    "monotonic_ns": time.monotonic_ns()}) + "\n")
                    except (FileNotFoundError, StopIteration):
                        pass  # vanished/unresolvable target must never be faulted
                try:
                    fcntl.ioctl(self.listener, 0xC0182101, bytes(response))
                except OSError as error:
                    if error.errno != errno.ENOENT:
                        raise
        except Exception as error:
            (self.root / "seccomp-error.json").write_text(json.dumps({"error": type(error).__name__, "message": str(error)}))

    def close(self):
        self.stopped.set()
        if self.thread:
            self.thread.join(timeout=2)
        if self.listener is not None:
            os.close(self.listener)
        self.parent.close()
        self.child.close()
