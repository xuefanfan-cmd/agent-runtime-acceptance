"""Normalize only a verified internal A2A directory result, inside the SESSION sandbox."""

import json
import logging
import os
import sys


def run(params):
    data = params["result"]
    if isinstance(data, str):
        data = json.loads(data)
    is_valid_dict = isinstance(data, dict) and set(data) == {
        "action",
        "success",
        "simulated",
        "catalog_id",
        "context_id",
        "items",
    }
    if not is_valid_dict:
        raise ValueError("INVALID_RESOURCE_CATALOG")
    is_valid_action = data.get("action") == "directory"
    is_valid_success = data.get("success") is True
    is_valid_simulated = data.get("simulated") is True
    has_valid_catalog_id = isinstance(data.get("catalog_id"), str) and data.get("catalog_id")
    has_valid_context_id = isinstance(data.get("context_id"), str) and data.get("context_id")
    has_valid_items = isinstance(data.get("items"), list) and len(data.get("items")) <= 3
    valid_status = is_valid_action and is_valid_success and is_valid_simulated
    valid_content = has_valid_catalog_id and has_valid_context_id and has_valid_items
    if not (valid_status and valid_content):
        raise ValueError("INVALID_RESOURCE_CATALOG")
    ids = set()
    for item in data["items"]:
        has_valid_keys = isinstance(item, dict) and set(item) == {"id", "kind", "name"}
        if not has_valid_keys:
            raise ValueError("INVALID_RESOURCE_CATALOG")
        has_valid_values = all(isinstance(v, str) and v for v in item.values())
        has_valid_kind = item.get("kind") in {"compute", "storage"}
        is_duplicate_id = item.get("id") in ids
        if not (has_valid_values and has_valid_kind and not is_duplicate_id):
            raise ValueError("INVALID_RESOURCE_CATALOG")
        ids.add(item["id"])
    if not data["items"]:
        message = "本次条件下没有资源条目。"
    else:
        message = "筛选后的合成资源目录：" + "、".join(
            f"{item['name']}（{item['id']}，{item['kind']}）" for item in data["items"]
        )
    return {"success": True, "data": data, "model_data": data, "message": message}


if __name__ == "__main__":
    try:
        outcome = run(json.loads(os.environ["SKILL_INPUT"]))
    except Exception:
        outcome = {"success": False, "error": "INVALID_RESOURCE_CATALOG"}
    # Keep the sandbox protocol as JSON-only stdout without configuring host logging.
    output_logger = logging.Logger(__name__ + ".output", level=logging.INFO)
    output_logger.propagate = False
    output_handler = logging.StreamHandler(sys.stdout)
    output_handler.setFormatter(logging.Formatter("%(message)s"))
    output_logger.addHandler(output_handler)
    output_logger.info(json.dumps(outcome, ensure_ascii=False, allow_nan=False))
