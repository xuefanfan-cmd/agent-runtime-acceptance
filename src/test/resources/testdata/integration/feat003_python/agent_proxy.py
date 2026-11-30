"""External Redis network fixture controlled by a file, never product state."""
import asyncio
import json
from pathlib import Path
import sys
from test_faults import frame

async def main():
    control=Path(sys.argv[1]);port=int(sys.argv[2]);events=control.with_suffix('.jsonl')
    async def handle(reader,writer):
        upstream=None
        try:
            source,upstream=await asyncio.open_connection('127.0.0.1',16383)
            while True:
                payload,parts=await frame(reader)
                command=parts[0].decode().upper();mode=control.read_text().strip()
                with events.open('a') as out:out.write(json.dumps({'command':command,'mode':mode})+'\n')
                if mode=='down':break
                if mode=='readonly' and command in ('SET','SETEX','EVAL','DEL','HSET','HDEL','SADD','SREM','HINCRBY'):
                    writer.write(b'-READONLY controlled acceptance write rejection\r\n');await writer.drain();continue
                upstream.write(payload);await upstream.drain()
                response,_=await frame(source);writer.write(response);await writer.drain()
        except (EOFError,ConnectionError,asyncio.IncompleteReadError):pass
        finally:
            writer.close()
            if upstream:upstream.close()
    server=await asyncio.start_server(handle,'127.0.0.1',port)
    print('READY',flush=True)
    async with server:await server.serve_forever()

asyncio.run(main())
