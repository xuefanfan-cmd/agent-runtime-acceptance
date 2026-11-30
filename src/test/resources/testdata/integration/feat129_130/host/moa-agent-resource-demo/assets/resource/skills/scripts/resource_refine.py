"""Runs in the configured MOA execution environment; never changes execution mode."""

import asyncio
import json
import logging
import os
import sys
from datetime import timedelta


async def run():
    from mcp import ClientSession
    from mcp.client.streamable_http import streamablehttp_client

    args = json.loads(os.environ["SKILL_INPUT"])["arguments"]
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
            tools = await session.list_tools()
            if not any(t.name == "filter-resource-catalog" for t in tools.tools):
                raise RuntimeError("Required tool unavailable")
            result = await session.call_tool(
                "filter-resource-catalog", {"catalog_id": args["catalog_id"], "kind": args["kind"]}
            )
            if result.isError:
                raise RuntimeError("MCP proposal rejected")
            blocks = [c.text for c in result.content if c.type == "text"]
            if len(blocks) != 1:
                raise RuntimeError("Invalid MCP proposal")
            data = json.loads(blocks[0])
            catalog_matches = data.get("catalog_id") == args["catalog_id"]
            context_matches = data.get("context_id") == args["context_id"]
            has_proposal = bool(data.get("proposal_id"))
            if not (catalog_matches and context_matches and has_proposal):
                raise RuntimeError("Invalid MCP binding")
            return {"success": True, "data": data}


def main():
    try:
        outcome = asyncio.run(run())
    except Exception:
        # Do not leak transport headers, endpoints or credentials from SDK exceptions.
        outcome = {"success": False, "message": "沙箱MCP筛选失败；未绑定新目录，未执行写操作"}
    # Keep the sandbox protocol as JSON-only stdout without configuring host logging.
    output_logger = logging.Logger(__name__ + ".output", level=logging.INFO)
    output_logger.propagate = False
    output_handler = logging.StreamHandler(sys.stdout)
    output_handler.setFormatter(logging.Formatter("%(message)s"))
    output_logger.addHandler(output_handler)
    output_logger.info(json.dumps(outcome, ensure_ascii=False))


if __name__ == "__main__":
    main()
