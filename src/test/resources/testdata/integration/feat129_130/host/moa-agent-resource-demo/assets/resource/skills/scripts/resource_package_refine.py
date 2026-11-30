"""Obtain one alternate resource-package proposal over real MCP inside the sandbox."""

import asyncio
import json
import logging
import os
import sys
from datetime import timedelta


async def run():
    from mcp import ClientSession
    from mcp.client.streamable_http import streamablehttp_client

    params = json.loads(os.environ["SKILL_INPUT"])
    args = params["arguments"]
    if params.get("versions", {}).get("allocate") or params.get("versions", {}).get("refine_bind"):
        raise ValueError("BATCH_CHANGE_NOT_ALLOWED")
    headers = {
        "appAccessCheckToken": os.environ["RESOURCE_MCP_TOKEN"],
        "app_name": os.environ["RESOURCE_MCP_APP"],
        "X-Demo-Context": args["context_id"],
    }
    async with streamablehttp_client(
        os.environ["RESOURCE_MCP_URL"], headers=headers, timeout=timedelta(seconds=20)
    ) as (read, write, _):
        async with ClientSession(read, write) as session:
            await session.initialize()
            reply = await session.call_tool("next-resource-packages", {"recommendation_id": args["recommendation_id"]})
            blocks = [c.text for c in reply.content if c.type == "text"]
            if reply.isError or len(blocks) != 1:
                raise ValueError("MCP_PACKAGE_PROPOSAL_FAILED")
            data = json.loads(blocks[0])
            context_matches = data.get("context_id") == args["context_id"]
            recommendation_matches = data.get("recommendation_id") == args["recommendation_id"]
            is_successful = data.get("success") is True
            is_batch_two = data.get("batch") == 2
            has_proposal_id = bool(data.get("proposal_id"))
            valid_origin = context_matches and recommendation_matches
            valid_proposal = is_successful and is_batch_two and has_proposal_id
            if not (valid_origin and valid_proposal):
                raise ValueError("INVALID_PACKAGE_PROPOSAL")
            return {"success": True, "data": data}


if __name__ == "__main__":
    try:
        result = asyncio.run(run())
    except Exception:
        result = {"success": False, "error": "MCP_PACKAGE_PROPOSAL_FAILED"}
    # Keep the sandbox protocol as JSON-only stdout without configuring host logging.
    output_logger = logging.Logger(__name__ + ".output", level=logging.INFO)
    output_logger.propagate = False
    output_handler = logging.StreamHandler(sys.stdout)
    output_handler.setFormatter(logging.Formatter("%(message)s"))
    output_logger.addHandler(output_handler)
    output_logger.info(json.dumps(result, ensure_ascii=False))
