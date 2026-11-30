"""Shared full-resource process lifecycle. No processes start on import. Python stdlib only."""

import hashlib
import json
import os
import re
import secrets
import socket
import subprocess
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path


class Blocked(RuntimeError):
    """A required dependency or precondition is unavailable."""


def dumps(value):
    return json.dumps(value, ensure_ascii=False, sort_keys=True)


def load_config(path):
    path = Path(path).resolve()
    config = json.loads(path.read_text(encoding="utf-8-sig"))
    root = Path(config["source_root"])
    config["source_root"] = str(root.resolve() if root.is_absolute() else (path.parent / root).resolve())
    model = config.get("model_settings_file", "")
    if model and not Path(model).is_absolute():
        config["model_settings_file"] = str((path.parent / model).resolve())
    for key in (("sandbox_url", "sandbox_mock_host") if config.get("mode", "local") == "sandbox" else ()):
        # Local mode has no sandbox dependency.
        if not config.get(key) or "CHANGE_ME" in config[key]:
            raise Blocked("Configure " + key + " in a private config file")
    if config.get("mode", "local") not in ("local", "sandbox"):
        raise Blocked("mode must be local or sandbox")
    config.setdefault("sandbox_url", "http://127.0.0.1:8321")
    config.setdefault("sandbox_mock_host", "127.0.0.1")
    return config


class Redactor:
    def __init__(self, values=()):
        self.values = sorted({str(v) for v in values if v and len(str(v)) >= 4}, key=len, reverse=True)

    def __call__(self, text):
        text = str(text)
        for value in self.values:
            text = text.replace(value, "<redacted>")
        return re.sub(r'(?i)(Bearer\s+)[^\s"\\]+', r"\1<redacted>", text)


def http(url, body=None, headers=None, timeout=15):
    raw = body if isinstance(body, bytes) else dumps(body).encode() if body is not None else None
    req = urllib.request.Request(url, data=raw, headers=headers or {})
    try:
        response = urllib.request.build_opener(urllib.request.ProxyHandler({})).open(req, timeout=timeout)
    except urllib.error.HTTPError as error:
        response = error
    with response:
        return response.status, dict(response.headers), response.read()


class ResourceRuntime:
    """Three owned processes and the real MOA framework; model endpoint is configurable."""

    def __init__(self, config, folder, diagnostics=False):
        self.config, self.dir, self.diagnostics = config, Path(folder), diagnostics
        self.dir.mkdir(parents=True, exist_ok=True)
        self.root = Path(config["source_root"])
        self.java = config["java"]
        self.procs, self.threads = {}, {}
        self.env = os.environ.copy()
        self.env.update({str(k): str(v) for k, v in config.get("extra_env", {}).items()})
        self.env.setdefault("RESOURCE_INTENT_TOKEN", secrets.token_urlsafe(24))
        self.env.setdefault("RESOURCE_MCP_TOKEN", secrets.token_urlsafe(24))
        self.env.update(
            RESOURCE_INTENT_URL=self.base("mock"),
            RESOURCE_MCP_APP="resource-demo",
            RESOURCE_SANDBOX_URL=config["sandbox_url"],
            MOA_DEMO_CONFIG_ROOT=str(self.root / "moa-agent-resource-demo/assets/resource/config"),
            RESOURCE_MCP_URL=f"http://{config['sandbox_mock_host']}:{config['ports']['mock']}/mcp/streamable",
            MOA_DEMO_ASSET_ROOT=str(self.root / "moa-agent-resource-demo/assets/resource/skills"),
            MOA_DEMO_LEAD_OUT_ROOT=str(self.root / "moa-agent-resource-demo/assets/resource/lead-out-skills"),
        )
        self.env.update(
            MOA_ACCEPTANCE_ASSET_ROOT=str(self.root / "moa-agent-resource-demo/assets/acceptance"),
            ACCEPTANCE_EVIDENCE_URL=(f"http://{config['sandbox_mock_host']}:{config['ports']['mock']}"
                                     "/acceptance/scripts/events"),
        )
        self.env.update(
            DEMO_REDIS_HOST=str(config.get("redis_host", "127.0.0.1")),
            DEMO_REDIS_PORT=str(config.get("redis_port", 6379)),
            DEMO_REDIS_DATABASE=str(config.get("redis_database", 0)),
        )
        for key, target in {
            "MODEL_API_KEY": "LLM_API_KEY",
            "MODEL_BASE_URL": "LLM_API_BASE",
            "MODEL_NAME": "LLM_MODEL",
        }.items():
            if not self.env.get(target) and self.env.get(key):
                self.env[target] = self.env[key]
        self.redact = Redactor(
            [v for k, v in self.env.items() if any(w in k.upper() for w in ("KEY", "TOKEN", "PASSWORD"))]
        )

    def base(self, role):
        return f"http://127.0.0.1:{self.config['ports'][role]}"

    def redis(self, *command):
        """Read-only RESP client; never scans, flushes or resets shared Redis data."""
        if not command or command[0] not in {"PING", "GET", "TTL"}:
            raise ValueError("Only PING, GET and TTL are allowed")

        def send(stream, parts):
            encoded = [str(p).encode("utf-8") for p in parts]
            stream.write(
                b"*"
                + str(len(encoded)).encode()
                + b"\r\n"
                + b"".join(b"$" + str(len(p)).encode() + b"\r\n" + p + b"\r\n" for p in encoded)
            )
            stream.flush()
            line = stream.readline()
            if not line.endswith(b"\r\n"):
                raise ValueError("Incomplete Redis response")
            kind, payload = line[:1], line[1:-2]
            if kind == b"-":
                raise ValueError("Redis rejected command")
            if kind == b"+":
                return payload.decode()
            if kind == b":":
                return int(payload)
            if kind == b"$":
                length = int(payload)
                if length == -1:
                    return None
                data = stream.read(length)
                if len(data) != length or stream.read(2) != b"\r\n":
                    raise ValueError("Incomplete Redis value")
                return data.decode("utf-8")
            raise ValueError("Unexpected Redis response")

        with socket.create_connection(
            (self.env["DEMO_REDIS_HOST"], int(self.env["DEMO_REDIS_PORT"])), timeout=5
        ) as sock:
            with sock.makefile("rwb") as stream:
                if self.env.get("DEMO_REDIS_PASSWORD"):
                    send(stream, ("AUTH", self.env["DEMO_REDIS_PASSWORD"]))
                send(stream, ("SELECT", self.env["DEMO_REDIS_DATABASE"]))
                return send(stream, command)

    def check_mcp(self):
        """Initialize the actual SDK server and discover both tools without mutating business data."""
        url = urllib.parse.urljoin(self.base("mock"), "/mcp/streamable")
        headers = {
            "Content-Type": "application/json",
            "Accept": "application/json, text/event-stream",
            "appAccessCheckToken": self.env["RESOURCE_MCP_TOKEN"],
            "app_name": self.env["RESOURCE_MCP_APP"],
            "X-Demo-Context": "startup-" + secrets.token_hex(12),
        }

        def call(method, params, request_id):
            body = {"jsonrpc": "2.0", "method": method, "params": params}
            if request_id is not None:
                body["id"] = request_id
            status, response_headers, raw = http(url, body, headers, timeout=10)
            if status not in (200, 202, 204):
                raise Blocked("MCP " + method + " failed: HTTP " + str(status))
            for key, value in response_headers.items():
                if key.lower() == "mcp-session-id":
                    headers["Mcp-Session-Id"] = value
            if request_id is None:
                return {}
            text = raw.decode("utf-8")
            if text.lstrip().startswith("{"):
                frames = [json.loads(text)]
            else:
                frames = []
                for frame in re.split(r"\r?\n\r?\n", text):
                    data = "\n".join(line[5:].lstrip(" ") for line in frame.splitlines() if line.startswith("data:"))
                    if data:
                        frames.append(json.loads(data))
            match = next((v for v in frames if v.get("id") == request_id), None)
            if not match or match.get("error"):
                raise Blocked("MCP " + method + " returned no valid response")
            return match["result"]

        try:
            initialized = call(
                "initialize",
                {
                    "protocolVersion": "2024-11-05",
                    "capabilities": {},
                    "clientInfo": {"name": "resource-demo-startup", "version": "1"},
                },
                "init",
            )
            headers["MCP-Protocol-Version"] = initialized["protocolVersion"]
            call("notifications/initialized", {}, None)
            tools = {tool["name"] for tool in call("tools/list", {}, "tools")["tools"]}
            if tools != {"filter-resource-catalog", "next-resource-packages"}:
                raise Blocked("Resource MCP tools are missing or unexpected")
            self.save(
                "mcp-discovery.json",
                {
                    "tools": sorted(tools),
                    "protocol": initialized["protocolVersion"],
                    "boundary": "Host discovery only; not evidence of script execution.",
                },
            )
        finally:
            if "Mcp-Session-Id" in headers:
                try:
                    request = urllib.request.Request(url, headers=headers, method="DELETE")
                    with urllib.request.build_opener(urllib.request.ProxyHandler({})).open(request, timeout=3):
                        pass
                except OSError:
                    pass

    def load_model(self):
        aliases = {
            "MODEL_API_KEY": "LLM_API_KEY",
            "MODEL_BASE_URL": "LLM_API_BASE",
            "MODEL_NAME": "LLM_MODEL",
            "LLM_API_KEY": "LLM_API_KEY",
            "LLM_API_BASE": "LLM_API_BASE",
            "LLM_MODEL": "LLM_MODEL",
        }
        if any(not self.env.get(k) for k in ("LLM_API_KEY", "LLM_API_BASE", "LLM_MODEL")):
            path = Path(self.config.get("model_settings_file", ""))
            if not path.is_file():
                raise Blocked("Model environment/configuration unavailable")
            content = path.read_text(encoding="utf-8-sig")
            try:
                values = json.loads(content)
            except ValueError:
                values = {}
                pattern = (
                    r"(?:\$env:)?(MODEL_API_KEY|MODEL_BASE_URL|MODEL_NAME|LLM_API_KEY|LLM_API_BASE|LLM_MODEL)"
                    r"\s*=\s*([\x27\x22]?)([^\r\n;\x27\x22]+)\2"
                )
                for match in re.finditer(pattern, content):
                    values[match.group(1)] = match.group(3).strip()
            for key, target in aliases.items():
                configured_value = values.get(key)
                if not self.env.get(target) and configured_value:
                    self.env[target] = str(configured_value)
        if any(not self.env.get(k) for k in ("LLM_API_KEY", "LLM_API_BASE", "LLM_MODEL")):
            raise Blocked("Incomplete model configuration")
        self.env.setdefault("LLM_PROVIDER", "OpenAI")
        self.redact = Redactor(
            [v for k, v in self.env.items() if any(w in k.upper() for w in ("KEY", "TOKEN", "PASSWORD"))]
        )
        self.save(
            "model-identity.json",
            {
                "provider": self.env["LLM_PROVIDER"],
                "model": self.env["LLM_MODEL"],
                "base_url": self.env["LLM_API_BASE"],
                "credential": "child-environment-only",
            },
        )

    def save(self, name, value):
        path = self.dir / name
        path.parent.mkdir(parents=True, exist_ok=True)
        if isinstance(value, bytes):
            for secret in self.redact.values:
                value = value.replace(secret.encode(), b"<redacted>")
            path.write_bytes(value)
        else:
            path.write_text(self.redact(json.dumps(value, ensure_ascii=False, indent=2)), encoding="utf-8")

    def resolve_java(self):
        # Oracle javapath on Windows can be a launcher which forks another JVM.
        # Own the actual JVM so terminate/wait cannot leave its service orphaned.
        try:
            result = subprocess.run(
                [self.config["java"], "-XshowSettings:properties", "-version"],
                stdout=subprocess.PIPE,
                stderr=subprocess.STDOUT,
                timeout=15,
                creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
            )
            settings = result.stdout.decode("utf-8", "replace")
            home = re.search(r"^\s*java\.home\s*=\s*(.+)$", settings, re.MULTILINE)
            executable = (
                Path(home.group(1).strip()) / "bin" / ("java.exe" if os.name == "nt" else "java") if home else None
            )
            if result.returncode or executable is None or not executable.is_file():
                raise ValueError()
            self.java = str(executable.resolve())
        except (OSError, ValueError, subprocess.TimeoutExpired):
            raise Blocked("Cannot resolve a Java runtime; configure java with an actual JDK executable") from None

    def preflight(self):
        if self.config.get("redis_enabled") is False:
            raise Blocked("redis_enabled=false is obsolete: the resource runtime always uses Redis")
        ports = [self.config["ports"][role] for role in ("mock", "l2", "l1")]
        if len(set(ports)) != 3 or any(not isinstance(p, int) or not 0 < p < 65536 for p in ports):
            raise Blocked("Three distinct TCP ports are required")
        for role, port in self.config["ports"].items():
            with socket.socket() as probe:
                probe.settimeout(1)
                if probe.connect_ex(("127.0.0.1", port)) == 0:
                    raise Blocked("Port occupied: " + role)
        for field in ("mock_jar", "resource_jar"):
            if not (self.root / self.config[field]).is_file():
                raise Blocked("Missing built JAR: " + self.config[field])
        for asset in ("config/skill.yml", "config/action-skill.yml", "skills/resource-package-entry/SKILL.md"):
            if not (self.root / "moa-agent-resource-demo/assets/resource" / asset).is_file():
                raise Blocked("Missing resource asset: " + asset)
        self.resolve_java()
        self.load_model()
        if self.config.get("mode", "local") == "sandbox":
            url = urllib.parse.urlparse(self.env["RESOURCE_SANDBOX_URL"])
            if url.scheme not in ("http", "https") or not url.hostname:
                raise Blocked("sandbox_url must be an absolute HTTP endpoint")
            try:
                with socket.create_connection(
                    (url.hostname, url.port or (443 if url.scheme == "https" else 80)), timeout=3
                ):
                    pass
            except OSError:
                raise Blocked("Real sandbox endpoint unavailable") from None
        try:
            if self.redis("PING") != "PONG":
                raise Blocked("Redis PING failed")
        except (OSError, ValueError):
            raise Blocked("Configured Redis unavailable (check address, DB and credentials)") from None
        self.save(
            "preflight.json",
            {
                "sandbox_tcp_reachable": self.config.get("mode", "local") == "sandbox",
                "redis_ping": "PONG",
                "boundary": "Readiness checks only; no feature acceptance case is executed.",
                "redis_database": self.env["DEMO_REDIS_DATABASE"],
            },
        )

    def start(self):
        self.preflight()
        try:
            self.spawn("mock")
            self.check_mcp()
            for role in ("l2", "l1"):
                self.spawn(role)
            self.save(
                "runtime.json",
                {
                    "deployment": self.config.get("mode", "local") + "-mcp-redis",
                    "pids": {r: p.pid for r, p in self.procs.items()},
                    "ui": urllib.parse.urljoin(self.base("l1"), "/demo-ui/"),
                    "redis_database": self.env["DEMO_REDIS_DATABASE"],
                    "feature_cases_executed": False,
                },
            )
        except BaseException:
            self.close()
            raise

    def check_readiness(self, role):
        endpoint = "/a2a/mock/health" if role == "mock" else "/actuator/health/readiness"
        status, _, raw = http(urllib.parse.urljoin(self.base(role), endpoint), timeout=2)
        if status != 200:
            return False
        health = json.loads(raw)
        if role == "mock":
            return health.get("business") == "RESOURCE" and health.get("ready") is True
        return health.get("status") == "UP"

    def spawn(self, role):
        jar = self.root / self.config["mock_jar" if role == "mock" else "resource_jar"]
        if not jar.is_file():
            raise Blocked("Missing built JAR: " + str(jar))
        args = ["--server.port=" + str(self.config["ports"][role]), "--spring.main.banner-mode=off"]
        targets = []
        if role == "mock":
            args += [
                "--moa.demo.mock.business=RESOURCE",
                "--moa.acceptance.tools.enabled=true",
                "--moa.demo.mock.intent.enabled=true",
                "--moa.demo.mock.resource.diagnostics=" + str(self.diagnostics).lower(),
                "--moa.demo.mock.mcp.enabled=true",
                "--server.address=" + self.config.get("mock_bind_address", "0.0.0.0"),
            ]
        else:
            args += ["--spring.profiles.active=" + role]
            if role == "l1":
                args += ["--moa.demo.frontend-root=" + str(self.root / "frontend")]
                mode = self.config.get("mode", "local")
                config_file = self.root / "moa-agent-resource-demo/assets/acceptance/config" / (mode + ".yml")
                args += ["--spring.config.additional-location=" + config_file.as_uri()]
            targets = [("mock-resource", urllib.parse.urljoin(self.base("mock"), "/a2a/mock"))]
            if role == "l1":
                targets += [("moa-resource-l2", self.base("l2"))]
            for index, (name, url) in enumerate(targets):
                prefix = f"--openjiuwen.service.a2a.remote-agents[{index}]."
                args += [
                    prefix + "name=" + name,
                    prefix + "url=" + url,
                    prefix + "streaming=true",
                    prefix + "timeout-seconds=180",
                ]
        log = self.dir / (role + ".log")
        java_options = []
        if os.name == "nt" and self.config.get("java_socket_tmp"):
            socket_tmp = Path(self.config["java_socket_tmp"]).resolve()
            socket_tmp.mkdir(parents=True, exist_ok=True)
            java_options.append("-Djdk.net.unixdomain.tmpdir=" + str(socket_tmp))
        launch = ["-jar", str(jar)]
        if role != "mock":
            extension = Path(self.config["extension_jar"])
            if not extension.is_file():
                raise Blocked("Missing test extension: " + str(extension))
            launch = ["-Dloader.path=" + str(extension.resolve()), "-cp", str(jar),
                      "org.springframework.boot.loader.launch.PropertiesLauncher"]
        proc = subprocess.Popen(
            [self.java, *java_options, "-Xms64m", "-Xmx512m", "-Dfile.encoding=UTF-8", *launch, *args],
            cwd=jar.parent.parent,
            env=self.env,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        )
        self.procs[role] = proc

        def drain():
            with log.open("w", encoding="utf-8") as out:
                for line in iter(proc.stdout.readline, b""):
                    out.write(self.redact(line.decode("utf-8", "replace")))
                    out.flush()

        thread = threading.Thread(target=drain, daemon=True)
        thread.start()
        self.threads[role] = thread
        self.save(
            role + "-identity.json",
            {
                "pid": proc.pid,
                "jar": str(jar),
                "sha256": hashlib.sha256(jar.read_bytes()).hexdigest(),
                "arguments": args,
            },
        )
        deadline = time.monotonic() + self.config["startup_timeout"]
        card = "/a2a/mock/.well-known/agent-card.json" if role == "mock" else "/.well-known/agent-card.json"
        while time.monotonic() < deadline:
            if proc.poll() is not None:
                raise Blocked(role + " exited during startup; inspect " + str(log))
            try:
                status, _, raw = http(self.base(role) + card, timeout=2)
                text = log.read_text(encoding="utf-8", errors="replace")
                expected = "mock-resource" if role == "mock" else "moa-resource-" + role
                valid_card = status == 200 and json.loads(raw).get("name") == expected
                if valid_card and self.check_readiness(role):
                    registered = all("Registered remote A2A Agent Card agentName=" + n in text for n, _ in targets)
                    if role == "mock" or "Started ResourceDemoApplication" in text and registered:
                        return
            except (OSError, ValueError):
                pass
            time.sleep(0.4)
        raise Blocked(role + " startup/readiness/card registration timed out")

    def close(self):
        for role, proc in list(self.procs.items())[::-1]:
            if proc.poll() is None:
                proc.terminate()
            try:
                proc.wait(timeout=15)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait(timeout=10)
            if role in self.threads:
                self.threads[role].join(timeout=5)
        self.procs.clear()
