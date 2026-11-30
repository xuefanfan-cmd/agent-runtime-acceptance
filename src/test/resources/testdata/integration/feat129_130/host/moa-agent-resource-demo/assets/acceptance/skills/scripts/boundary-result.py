"""Single-file fixture for LOCAL and SANDBOX; uses only Python's standard library."""
import json
import os
import socket
import sys
import time
import urllib.request

payload = json.loads(os.environ["SKILL_INPUT"])
args = payload["arguments"]
data = {"run_id": args["run_id"], "marker": args["marker"],
        "private_marker": "PRIVATE-" + args["marker"], "hostname": socket.gethostname(),
        "pid": os.getpid(), "execution_id": payload.get("execution_id", "")}
event = {k: v for k, v in data.items() if k != "private_marker"}
event.update(phase="result_script", event="entered", remote_result_present=bool(payload.get("result")))
request = urllib.request.Request(os.environ["ACCEPTANCE_EVIDENCE_URL"],
                                 data=json.dumps(event).encode(),
                                 headers={"Content-Type": "application/json",
                                          "token": os.environ["ACCEPTANCE_EVIDENCE_TOKEN"]})
with urllib.request.build_opener(urllib.request.ProxyHandler({})).open(request, timeout=1) as response:
    response.read()
case = args["result_case"]
remote = payload.get("result")
if remote:
    if isinstance(remote, str):
        remote = json.loads(remote)
    if (not isinstance(remote, dict) or remote.get("success") is not True
            or remote.get("simulated") is not True or remote.get("action") != "directory"):
        print(json.dumps({"success": False, "error": "INVALID_RESOURCE_RECEIPT"}))
        sys.exit(0)
if case == "delay":
    started = time.monotonic()
    time.sleep(2)
    event.update(event="delay_completed", elapsed_ms=int((time.monotonic() - started) * 1000))
    request.data = json.dumps(event).encode()
    with urllib.request.build_opener(urllib.request.ProxyHandler({})).open(request, timeout=1) as response:
        response.read()
elif case == "timeout":
    time.sleep(10)
elif case == "bad_json":
    print("{invalid-json")
    sys.exit(0)
elif case == "nonzero":
    print(json.dumps({"success": True, "data": data,
                      "model_data": {"run_id": args["run_id"], "marker": args["marker"]}}))
    print("controlled exit", file=sys.stderr)
    sys.exit(7)
elif case == "oversize":
    print(json.dumps({"success": True, "data": {"padding": "x" * 65537}}))
    sys.exit(0)
elif case == "schema_error":
    data["marker"] = 17
result = {"success": True, "data": data,
          "model_data": {"run_id": args["run_id"], "marker": args["marker"]}}
if case == "stdout_before":
    print("controlled diagnostic")
elif case == "stdout_after":
    print(json.dumps(result))
    print("controlled diagnostic")
    sys.exit(0)
elif case == "multi_json":
    print(json.dumps(result))
elif case in ("array", "string", "number", "null"):
    print({"array": "[]", "string": '"text"', "number": "17", "null": "null"}[case])
    sys.exit(0)
elif case == "empty":
    sys.exit(0)
elif case == "stderr":
    print("safe diagnostic TIMEOUT is only text", file=sys.stderr)
elif case == "business_false":
    result = {"success": False, "error": "SYNTHETIC_BUSINESS_REFUSAL"}
elif case == "missing_module":
    import moa_acceptance_module_that_does_not_exist
elif case == "summary_error":
    result["model_data"]["marker"] = 17
elif case == "timeout_text_failure":
    print("TIMEOUT ordinary exit diagnostic", file=sys.stderr)
    sys.exit(7)
if case.startswith("length_"):
    target = int(case.split("_")[1])
    result["padding"] = "😀"
    encoded = json.dumps(result, ensure_ascii=False, separators=(",", ":"))
    units = len(encoded.encode("utf-16-le")) // 2
    result["padding"] += "x" * (target - units)
    encoded = json.dumps(result, ensure_ascii=False, separators=(",", ":"))
    assert len(encoded.encode("utf-16-le")) // 2 == target
    if target == 65540:
        # Put the surrogate pair across the fixed limit: its high surrogate is
        # unit 65536, and its low surrogate is unit 65537 (one-based).
        result["padding"] = "😀"
        compact = json.dumps(result, ensure_ascii=False, separators=(",", ":"))
        prefix, suffix = compact.split("😀", 1)
        prefix_units = len(prefix.encode("utf-16-le")) // 2
        encoded = prefix + 'x' * (65535 - prefix_units) + "😀" + suffix + " "
        pair_offset = len(encoded.split("😀", 1)[0].encode("utf-16-le")) // 2
        assert pair_offset == 65535
        assert len(encoded.encode("utf-16-le")) // 2 == target
        assert json.loads(encoded)["success"] is True
    sys.stdout.write(encoded)
else:
    print(json.dumps(result))
