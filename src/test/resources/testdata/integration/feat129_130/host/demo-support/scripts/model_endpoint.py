"""Loopback OpenAI fixture with explicit, ordered per-run scripts. Never calls a real model."""
import argparse
import copy
import json
import os
import re
import threading
import time
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path


class State:
    def __init__(self, folder):
        self.lock = threading.Lock()
        self.runs = {}
        self.folder = folder
        folder.mkdir(parents=True, exist_ok=True)

    def configure(self, run, body):
        steps = body.get("steps")
        if not re.fullmatch(r"[A-Za-z0-9_-]{1,128}", run) or not isinstance(steps, list) or not steps:
            raise ValueError("run must be a safe identifier and steps a nonempty list")
        for step in steps:
            if not isinstance(step, dict) or not isinstance(step.get("match"), dict):
                raise ValueError("Each step requires match")
            match = step["match"]
            if not match or set(match) - {"tools_include", "messages_contain", "last_role"}:
                raise ValueError("Use tools_include, messages_contain and/or last_role")
            for field in ("tools_include", "messages_contain"):
                if field in match and (not isinstance(match[field], list)
                                       or not all(isinstance(v, str) and v for v in match[field])):
                    raise ValueError(field + " must contain nonempty strings")
            message = step.get("message")
            if not isinstance(message, dict) or message.get("role", "assistant") != "assistant":
                raise ValueError("Each step requires an assistant message")
            if not isinstance(message.get("content"), (str, type(None))):
                raise ValueError("content must be a string or null")
            for call in message.get("tool_calls", []):
                fn = call.get("function", {})
                if call.get("type") != "function" or not fn.get("name") or not isinstance(fn.get("arguments"), str):
                    raise ValueError("tool_calls requires type=function, name and string arguments")
        with self.lock:
            if run in self.runs:
                raise ValueError("Delete the existing run before reconfiguring it")
            self.runs[run] = {"steps": copy.deepcopy(steps), "cursor": 0, "requests": []}

    def respond(self, body):
        messages = json.dumps(body.get("messages", []), ensure_ascii=False)
        names = {v.get("function", {}).get("name") for v in body.get("tools", [])}
        with self.lock:
            # Unique marker must propagate in the actual model-visible messages.
            matches = [run for run in self.runs if "RUN_ID=" + run + ";" in messages]
            if len(matches) != 1:
                raise ValueError("Expected exactly one configured RUN_ID=<id>; in messages")
            run = matches[0]
            state = self.runs[run]
            if len(state["requests"]) >= 1000:
                raise ValueError("Request limit reached; archive and reset the run")
            record = {"request": copy.deepcopy(body), "step": state["cursor"], "matched": False}
            state["requests"].append(record)
            try:
                if state["cursor"] >= len(state["steps"]):
                    raise ValueError("Script exhausted")
                step = state["steps"][state["cursor"]]
                match = step["match"]
                last_role = body.get("messages", [{}])[-1].get("role") if body.get("messages") else None
                if (not set(match.get("tools_include", [])).issubset(names)
                        or not all(s in messages for s in match.get("messages_contain", []))
                        or ("last_role" in match and match["last_role"] != last_role)):
                    raise ValueError("Request did not match the next scripted step")
                message = copy.deepcopy(step["message"])
                message.setdefault("role", "assistant")
                message.setdefault("content", None)
                for call in message.get("tool_calls", []):
                    call.setdefault("id", "call_" + uuid.uuid4().hex)
                record.update(matched=True, response=message)
                state["cursor"] += 1
                return message
            except ValueError as error:
                record["error"] = str(error)
                raise
            finally:
                with (self.folder / (run + ".jsonl")).open("a", encoding="utf-8") as out:
                    out.write(json.dumps(record, ensure_ascii=False) + "\n")


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass  # Never log request headers or credentials.

    def send_json(self, status, body):
        raw = json.dumps(body, ensure_ascii=False).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def authorized(self, control=False):
        supplied = self.headers.get("X-Control-Token" if control else "Authorization", "")
        expected = self.server.control_token if control else "Bearer " + self.server.model_key
        if supplied != expected:
            self.send_json(403, {"error": {"message": "Forbidden"}})
            return False
        return True

    def do_GET(self):
        if self.path == "/health":
            self.send_json(200, {"status": "UP", "service": "moa-acceptance-model"})
        elif self.path.startswith("/control/runs/") and self.authorized(True):
            run = self.path.rsplit("/", 1)[-1]
            with self.server.state.lock:
                state = copy.deepcopy(self.server.state.runs.get(run))
            self.send_json(200 if state else 404, state or {"error": "Unknown run"})
        else:
            if not self.path.startswith("/control/runs/"):
                self.send_json(404, {"error": "Not found"})

    def do_DELETE(self):
        if not self.path.startswith("/control/runs/"):
            self.send_json(404, {"error": "Not found"})
            return
        if self.authorized(True):
            run = self.path.rsplit("/", 1)[-1]
            with self.server.state.lock:
                self.server.state.runs.pop(run, None)
            # Disk evidence is preserved; later runs append rather than erase it.
            self.send_json(200, {"removed": run})

    def do_POST(self):
        control = self.path.startswith("/control/runs/")
        if not control and self.path not in ("/v1/chat/completions", "/chat/completions"):
            self.send_json(404, {"error": "Not found"})
            return
        if not self.authorized(control):
            return
        try:
            size = int(self.headers.get("Content-Length", "0"))
            if not 0 < size <= 4_000_000:
                raise ValueError("Invalid request size")
            body = json.loads(self.rfile.read(size))
            if not isinstance(body, dict):
                raise ValueError("Object required")
            if control:
                self.server.state.configure(self.path.rsplit("/", 1)[-1], body)
                self.send_json(200, {"configured": True})
                return
            message = self.server.state.respond(body)
        except (ValueError, TypeError, AttributeError) as error:
            self.send_json(409, {"error": {"message": str(error), "type": "fixture_mismatch"}})
            return
        finish = "tool_calls" if message.get("tool_calls") else "stop"
        base = {"id": "chatcmpl-" + uuid.uuid4().hex, "created": int(time.time()),
                "model": body.get("model", "controlled-moa")}
        if body.get("stream"):
            self.send_response(200)
            self.send_header("Content-Type", "text/event-stream")
            self.send_header("Cache-Control", "no-cache")
            self.end_headers()
            delta = copy.deepcopy(message)
            for index, call in enumerate(delta.get("tool_calls", [])):
                call["index"] = index
            for content, reason in ((delta, None), ({}, finish)):
                chunk = dict(base, object="chat.completion.chunk", choices=[
                    {"index": 0, "delta": content, "finish_reason": reason}])
                self.wfile.write(("data: " + json.dumps(chunk, ensure_ascii=False) + "\n\n").encode())
                self.wfile.flush()
            self.wfile.write(b"data: [DONE]\n\n")
            self.wfile.flush()
        else:
            self.send_json(200, dict(base, object="chat.completion", choices=[
                {"index": 0, "message": message, "finish_reason": finish}],
                usage={"prompt_tokens": 0, "completion_tokens": 0, "total_tokens": 0}))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", type=int, default=19400)
    parser.add_argument("--logs", type=Path, default=Path("logs/model"))
    args = parser.parse_args()
    control = os.environ.get("ACCEPTANCE_MODEL_CONTROL_TOKEN", "")
    key = os.environ.get("LLM_API_KEY", "")
    if not control or not key:
        parser.error("Set ACCEPTANCE_MODEL_CONTROL_TOKEN and a synthetic LLM_API_KEY")
    server = ThreadingHTTPServer(("127.0.0.1", args.port), Handler)
    server.control_token, server.model_key = control, key
    server.state = State(args.logs)
    print("Controlled model listening on 127.0.0.1:" + str(args.port), flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
