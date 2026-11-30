"""Recording boundary for the authorized real model; credentials remain in memory."""
import argparse
import copy
import json
import os
import urllib.request
from http.server import ThreadingHTTPServer
from pathlib import Path
from model_endpoint import Handler, State


class RealState(State):
    def respond(self, body):
        messages = json.dumps(body.get("messages", []), ensure_ascii=False)
        with self.lock:
            matches = [run for run in self.runs if "RUN_ID=" + run + ";" in messages]
            if len(matches) != 1:
                raise ValueError("Expected one registered run")
            run = matches[0]
            if len(self.runs[run]["requests"]) >= 12:
                raise ValueError("Real model request limit reached")
            record = {"request": copy.deepcopy(body), "matched": True, "source": "real-model"}
            self.runs[run]["requests"].append(record)
        forwarded = copy.deepcopy(body)
        forwarded.update(model=os.environ["REAL_MODEL_NAME"], stream=False, thinking={"type": "disabled"})
        forwarded.pop("stream_options", None)
        request = urllib.request.Request(os.environ["REAL_MODEL_BASE"].rstrip("/") + "/chat/completions",
                                         data=json.dumps(forwarded).encode(),
                                         headers={"Content-Type": "application/json",
                                                  "Authorization": "Bearer " + os.environ["REAL_MODEL_KEY"]})
        try:
            with urllib.request.build_opener(urllib.request.ProxyHandler({})).open(request, timeout=90) as response:
                message = json.load(response)["choices"][0]["message"]
            record["response"] = message
            return message
        except Exception as error:
            # Provider bodies and exception text can contain request details; never persist them.
            record["error_type"] = type(error).__name__
            raise ValueError("Real model request failed: " + type(error).__name__) from None
        finally:
            with self.lock:
                with (self.folder / (run + ".jsonl")).open("a", encoding="utf-8") as out:
                    out.write(json.dumps(record, ensure_ascii=False) + "\n")


parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("--port", type=int, required=True)
parser.add_argument("--logs", type=Path, required=True)
args = parser.parse_args()
for variable in ("REAL_MODEL_KEY", "REAL_MODEL_BASE", "REAL_MODEL_NAME", "LLM_API_KEY", "ACCEPTANCE_MODEL_CONTROL_TOKEN"):
    if not os.environ.get(variable):
        parser.error("Missing runtime variable: " + variable)
server = ThreadingHTTPServer(("127.0.0.1", args.port), Handler)
server.control_token = os.environ["ACCEPTANCE_MODEL_CONTROL_TOKEN"]
server.model_key = os.environ["LLM_API_KEY"]
server.state = RealState(args.logs)
try:
    server.serve_forever()
finally:
    server.server_close()
