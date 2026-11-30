"""Owned Redis administration faults. Never reads or reconstructs product records."""
from contextlib import contextmanager
import json
import select
import subprocess
import sys
import uuid


class Redis:
    def __init__(self, local):
        self.local = local
        local.owned()
        self.command = ['docker','compose','-f',str(local.demo/'bus/compose.yml'),
                        'exec','-T','redis','redis-cli','--raw']

    def call(self, *args):
        return subprocess.run(self.command+list(args), check=True, capture_output=True,
                              text=True, timeout=10).stdout.strip()

    def info(self, section):
        return dict(line.split(':',1) for line in self.call('INFO',section).splitlines()
                    if ':' in line and not line.startswith('#'))

    @contextmanager
    def reject_writes(self, role):
        prefixes = {'caller':'feat096:travel-mainplan:', 'caller_exec':'feat096:travel-mainplan:outbox', 'callee':'feat096:travel-hotel:',
                    'relay':'feat096:relay:'}
        if role not in prefixes:
            raise ValueError('Unknown isolated store role')
        acl = subprocess.run(self.command[:-1]+['--json','ACL','GETUSER','default'],
                             check=True,capture_output=True,text=True,timeout=8)
        original=json.loads(acl.stdout)
        if isinstance(original,list):original=dict(zip(original[::2],original[1::2]))
        if original.get('keys')!='~*' or original.get('selectors'):
            raise ValueError('Existing Redis ACL must not be overwritten')
        all_prefixes={'feat096:travel-mainplan:','feat096:travel-trip:',
                      'feat096:travel-hotel:','feat096:travel-hotel-alt:','feat096:relay:'}
        restore=['ACL','SETUSER','default','resetkeys','~*']
        code="""import json,select,subprocess,sys
print('R',flush=True)
try:select.select([sys.stdin],[],[],210)
finally:subprocess.run(json.loads(sys.argv[1])+json.loads(sys.argv[2]),stdout=subprocess.DEVNULL,timeout=15)
"""
        guard=subprocess.Popen([sys.executable,'-c',code,json.dumps(self.command),json.dumps(restore)],
                               stdin=subprocess.PIPE,stdout=subprocess.PIPE,stderr=subprocess.DEVNULL)
        try:
            if not select.select([guard.stdout],[],[],5)[0] or guard.stdout.read(1)!=b'R':
                raise ValueError('Independent Redis restore guard unavailable')
            excluded='feat096:travel-mainplan:' if role=='caller_exec' else prefixes[role]
            # Redis EVALSHA checks each declared key for BOTH read and write.
            # Use combined grants for unaffected namespaces; split %R/%W
            # grants can reject Lua calls in otherwise unaffected leaves.
            allowed=['~'+p+'*' for p in sorted(all_prefixes-{excluded})]
            if role=='caller_exec':
                # AUTH verdict and pending writes remain enabled; only EXEC intent persistence fails.
                # Redis glob negation: preserve all other caller stores, including response
                # buffers and settlement dedup; only the outbox namespace starts with 'o'.
                allowed += ['~feat096:travel-mainplan:[^o]*']
            if self.call('ACL','SETUSER','default','resetkeys','%R~*',*allowed)!='OK':
                raise ValueError('Directional Redis write fault unavailable')
            probe=prefixes[role]+'fixture-probe:'+uuid.uuid4().hex
            denied=self.call('SET',probe,'probe','EX','30')
            if not denied.startswith('NOPERM'):
                raise ValueError('Real Redis write was not rejected')
            # A real Lua read/write canary proves unaffected roles remain usable.
            # Delete only the fixture's own unique keys through Lua itself.
            lua="redis.call('SET',KEYS[1],'probe','EX',30); redis.call('GET',KEYS[1]); redis.call('DEL',KEYS[1]); return 1"
            controls=[]
            for prefix in sorted(all_prefixes-{excluded}):
                key=prefix+'fixture-probe:'+uuid.uuid4().hex
                if self.call('EVAL',lua,'1',key)!='1':
                    raise ValueError('Write fault also blocks an unaffected role')
                controls.append(prefix)
            yield {'scope':'REDIS_ADMIN_WRITE_PERMISSION','role':role,'probeRejected':True,
                   'unaffectedLuaWriteControls':controls}
        finally:
            restored=self.call(*restore)=='OK'
            guard.stdin.close()
            guard.wait(timeout=20)
            guard.stdout.close()
            if not restored:raise ValueError('Redis write ACL restoration failed')
