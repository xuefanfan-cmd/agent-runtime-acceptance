"""Independent read-only observer using Core's public checkpointer SPI.

The process is started before the short-TTL Agent request so Core import time
cannot consume the observation window. No private keys or serializers asserted.
"""
import asyncio
import json
from pathlib import Path
import sys

from agent_runtime.bootstrap.cache_wiring import build_cache_if_configured
from agent_runtime.bootstrap.config.loader import ConfigSource, SourceKind
from openjiuwen.core.session.checkpointer.persistence import PersistenceCheckpointer
from single_report_agent.runtime.checkpoint_store import RuntimeCheckpointStore


async def main():
    config, exchange = Path(sys.argv[1]), Path(sys.argv[2])
    cache = build_cache_if_configured((ConfigSource(SourceKind.FILE, str(config)),))
    checkpoint = PersistenceCheckpointer(RuntimeCheckpointStore(cache, 60))
    (exchange / 'ready').write_text('ready')
    try:
        while not (exchange / 'stop').exists():
            for request in sorted(exchange.glob('*.request')):
                response = request.with_suffix('.response')
                if response.exists():
                    continue
                session = request.read_text()
                present = await checkpoint.session_exists(session)
                temporary = response.with_suffix('.writing')
                temporary.write_text(json.dumps({'present': present}))
                temporary.replace(response)
            await asyncio.sleep(.05)
    finally:
        await cache.aclose()


asyncio.run(main())
