"""Test-only TCP sink; counts every accepted connection, including health probes."""
import argparse
import json
import socket
import time

parser=argparse.ArgumentParser()
parser.add_argument('--port',type=int,required=True)
parser.add_argument('--output',required=True)
args=parser.parse_args()
with socket.socket() as server, open(args.output,'a',encoding='utf-8',buffering=1) as evidence:
    server.bind(('127.0.0.1',args.port))
    server.listen()
    print('READY',flush=True)
    while True:
        connection,address=server.accept()
        evidence.write(json.dumps({'accepted_ns':time.time_ns(),'peer':address[0]})+'\n')
        connection.close()
