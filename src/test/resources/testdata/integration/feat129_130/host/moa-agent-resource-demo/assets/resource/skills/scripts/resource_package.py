"""Resource-only lineage guards and validated result projections, run in SESSION sandbox."""

import json
import logging
import os
import sys


def require(condition, code):
    if not condition:
        raise ValueError(code)


def integer(value):
    require(isinstance(value, int) and not isinstance(value, bool) and 0 <= value <= 100000, "INVALID_QUOTA")
    return value


def catalog(results, versions):
    names = [n for n in ("recommend", "refine_bind") if versions.get(n, 0) > 0 and n in results]
    require(bool(names), "RECOMMENDATION_REQUIRED")
    name = max(names, key=lambda n: versions[n])
    require(versions.get("refine", 0) < versions[name], "CURRENT_BINDING_REQUIRED")
    data = results[name]
    if name == "refine_bind":
        require(data["source_version"] == versions.get("refine"), "STALE_PROPOSAL")
    return data, versions[name]


def selection(results, versions):
    current, version = catalog(results, versions)
    selected = results.get("select", {})
    require(
        selected.get("recommendation_version") == version and versions.get("select", 0) > version,
        "CURRENT_SELECTION_REQUIRED",
    )
    require(selected.get("recommendation_id") == current["recommendation_id"], "STALE_SELECTION")
    match = [p for p in current["packages"] if p["id"] == selected.get("package_id")]
    require(
        len(match) == 1 and match[0]["cost"] == selected["cost"] and match[0]["name"] == selected["name"],
        "INVALID_SELECTION",
    )
    return selected, versions["select"]


def quota(results, versions, name, selected_version):
    data = results.get(name, {})
    require(
        data.get("selection_version") == selected_version and versions.get(name, 0) > selected_version,
        "FRESH_QUOTA_REQUIRED",
    )
    require(versions.get(name, 0) > versions.get("allocate", 0), "REQUERY_AFTER_ALLOCATION_REQUIRED")
    return data


def guard(args, results, versions):
    action = args["action"]
    selected, version = selection(results, versions)
    require(
        args["recommendation_id"] == selected["recommendation_id"] and args["package_id"] == selected["package_id"],
        "INPUT_BINDING_MISMATCH",
    )
    if action == "project_quota":
        return selected, version
    project = quota(results, versions, "project_quota", version)
    cost = selected["cost"]
    if action == "shared_quota":
        require(project["available"] < cost and not versions.get("allocate"), "SHARED_QUERY_NOT_NEEDED")
    elif action == "allocate":
        shared = quota(results, versions, "shared_quota", version)
        gap = cost - project["available"]
        require(not versions.get("allocate") and 0 < gap <= shared["available"], "ALLOCATION_NOT_ALLOWED")
        require(integer(args["quantity"]) == gap, "EXACT_GAP_REQUIRED")
    else:
        require(action == "activate", "UNKNOWN_ACTION")
        require(not versions.get("activate") and project["available"] >= cost, "INSUFFICIENT_PROJECT_QUOTA")
        require(
            args["package_name"] == selected["name"] and integer(args["cost"]) == cost, "ACTIVATION_SELECTION_MISMATCH"
        )
    return selected, version


def run(params):
    args = params["arguments"]
    results, versions = params.get("results", {}), params.get("versions", {})
    action = args["action"]
    if action == "finish_unavailable":
        selected, version = selection(results, versions)
        require(
            args["recommendation_id"] == selected["recommendation_id"]
            and args["package_id"] == selected["package_id"],
            "INPUT_BINDING_MISMATCH",
        )
        require(not versions.get("allocate") and not versions.get("activate"), "WRITES_ALREADY_COMPLETED")
        project = quota(results, versions, "project_quota", version)
        shared = quota(results, versions, "shared_quota", version)
        require(versions["shared_quota"] > versions["project_quota"], "FRESH_SHARED_QUOTA_REQUIRED")
        cost = integer(selected["cost"])
        project_available, shared_available = integer(project["available"]), integer(shared["available"])
        gap = cost - project_available
        require(0 <= shared_available < gap, "QUOTA_NOT_INSUFFICIENT")
        summary = {
            "outcome": "NOT_ACTIVATED",
            "reason": "INSUFFICIENT_QUOTA",
            "recommendation_completed": True,
            "allocated": False,
            "activated": False,
            "package_id": selected["package_id"],
            "name": selected["name"],
            "cost": cost,
            "project_available": project_available,
            "shared_available": shared_available,
            "gap": gap,
            "shortfall": gap - shared_available,
        }
        return outcome(
            {**summary, "context_id": selected["context_id"], "recommendation_id": selected["recommendation_id"]},
            summary,
            f"已完成套餐推荐及选择。{selected['name']}需要{cost}单位额度，当前项目可用额度为"
            f"{project_available}，共享池可用额度为{shared_available}，无法补足所需额度；本次未调拨、未开通。",
        )
    if action == "select":
        current, version = catalog(results, versions)
        require(not versions.get("allocate"), "RESELECT_AFTER_ALLOCATION_NOT_SUPPORTED")
        matches = [p for p in current["packages"] if p.get("id") == args["package_id"]]
        require(len(matches) == 1, "PACKAGE_NOT_IN_CURRENT_BATCH")
        item = matches[0]
        data = {
            "package_id": item["id"],
            "name": item["name"],
            "cost": integer(item["cost"]),
            "recommendation_id": current["recommendation_id"],
            "context_id": current["context_id"],
            "recommendation_version": version,
        }
        return outcome(
            data,
            {key: data.get(key) for key in ("package_id", "name", "cost")},
            "已记录套餐选择，尚未调拨或开通。",
        )
    selected = None
    if action in ("project_quota", "shared_quota", "allocate", "activate"):
        selected, version = guard(args, results, versions)
        if params.get("result", {}) == {}:
            return {"allow": True}
    data = params.get("result", {})
    if isinstance(data, str):
        data = json.loads(data)
    require(
        isinstance(data, dict) and data.get("success") is True and data.get("simulated") is True, "REMOTE_RESULT_FAILED"
    )
    data = dict(data)
    if action in ("recommend", "refine_bind"):
        require(
            data["action"] == "recommended" and data["batch"] == (1 if action == "recommend" else 2),
            "INVALID_RECOMMENDATION",
        )
        items = data["packages"]
        require(isinstance(items, list) and len(items) == 2 and len({i["id"] for i in items}) == 2, "INVALID_PACKAGES")
        require(all(integer(i["cost"]) > 0 and i["name"] for i in items), "INVALID_PACKAGE_COST")
        if action == "refine_bind":
            proposal = results["refine"]
            require(
                data["context_id"] == proposal["context_id"] and data["packages"] == proposal["packages"],
                "PROPOSAL_BINDING_MISMATCH",
            )
            require(data["recommendation_id"] != proposal["recommendation_id"], "RECOMMENDATION_NOT_REPLACED")
            data["source_version"] = versions["refine"]
        summary = {k: data[k] for k in ("batch", "packages")}
        return outcome(
            data,
            summary,
            "当前推荐套餐："
            + "；".join(i["name"] + "（" + i["id"] + "，" + str(i["cost"]) + "单位额度）" for i in items),
        )
    require(
        data["context_id"] == selected["context_id"] and data["recommendation_id"] == selected["recommendation_id"],
        "FOREIGN_RESULT",
    )
    if action in ("project_quota", "shared_quota"):
        scope = "project" if action == "project_quota" else "shared"
        require(
            data["action"] == "quota" and data["scope"] == scope and data["package_id"] == selected["package_id"],
            "INVALID_QUOTA_RECEIPT",
        )
        integer(data["available"])
        data["selection_version"] = version
        return outcome(data, {"scope": scope, "available": data["available"]})
    require(isinstance(data.get("receipt_id"), str) and bool(data["receipt_id"]), "MISSING_RECEIPT")
    if action == "allocate":
        require(
            data["action"] == "allocated" and data["requested_quantity"] == args["quantity"],
            "INVALID_ALLOCATION_RECEIPT",
        )
        delivered = integer(data["quantity"])
        require(
            delivered <= args["quantity"]
            and data["project_before"] == results["project_quota"]["available"]
            and data["project_after"] == data["project_before"] + delivered
            and data["shared_after"] == results["shared_quota"]["available"] - delivered,
            "INVALID_ALLOCATION_VALUES",
        )
        return outcome(
            data,
            {k: data[k] for k in ("quantity", "project_after", "shared_after", "receipt_id")},
            "额度调拨已有回执，必须重新查询项目可用额度。",
        )
    require(
        data["action"] == "activated"
        and data["package_id"] == selected["package_id"]
        and data["name"] == selected["name"]
        and data["cost"] == selected["cost"],
        "INVALID_ACTIVATION_RECEIPT",
    )
    require(
        data["project_before"] == results["project_quota"]["available"]
        and data["project_after"] == data["project_before"] - selected["cost"],
        "INVALID_ACTIVATION_VALUES",
    )
    return outcome(
        data,
        {k: data[k] for k in ("package_id", "name", "cost", "receipt_id", "project_after")},
        "资源套餐已开通，以此正式回执为准。",
    )


def outcome(data, summary, message=None):
    result = {"success": True, "data": data, "model_data": summary}
    if message:
        result["message"] = message
    return result


if __name__ == "__main__":
    try:
        result = run(json.loads(os.environ["SKILL_INPUT"]))
    except Exception as error:
        result = {
            "success": False,
            "allow": False,
            "error": str(error) if isinstance(error, ValueError) else "INVALID_PACKAGE_RESULT",
        }
    # Keep the sandbox protocol as JSON-only stdout without configuring host logging.
    output_logger = logging.Logger(__name__ + ".output", level=logging.INFO)
    output_logger.propagate = False
    output_handler = logging.StreamHandler(sys.stdout)
    output_handler.setFormatter(logging.Formatter("%(message)s"))
    output_logger.addHandler(output_handler)
    output_logger.info(json.dumps(result, ensure_ascii=False, allow_nan=False))
