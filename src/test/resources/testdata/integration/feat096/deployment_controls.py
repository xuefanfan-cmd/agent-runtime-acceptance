"""Concrete controls for the owned local demo and existing public RDC APIs.

No product implementation replacement. All mutation is paired with a restore
operation; permission snapshots remain in this process and never reach disk.
"""
import json
import os
from pathlib import Path
import subprocess
import time
import urllib.request
import urllib.error
import uuid


class LocalControls:
    OPERATIONS = {'permissionDeny.arm', 'permissionDeny.observe', 'permissionDeny.restore',
                  'consumerOffsets', 'capacityConfiguration', 'capacityActivity', 'replicaExecutions', 'sseConnections',
                  'rdcDatabase.arm','rdcDatabase.observe','rdcDatabase.restore'}
    OPERATIONS |= {'calleeVerifyBarrier.' + action for action in ('arm', 'observe', 'restore')}
    OPERATIONS |= {'capacitySettings.' + action for action in ('arm', 'observe', 'restore')}
    OPERATIONS |= {'sendBarrier.' + action for action in ('arm', 'observe', 'restore')}
    OPERATIONS |= {'identityDependency.' + action for action in ('arm', 'observe', 'restore')}
    OPERATIONS |= {'identityExpiry'}
    OPERATIONS |= {'identityRevocation.' + action for action in ('arm', 'observe', 'restore')}
    OPERATIONS |= {'auditDependency.' + action for action in ('arm', 'observe', 'restore')}

    def __init__(self, v):
        self.v=v
        self.saved={}
        default_demo = (Path(__file__).resolve().parents[6].parent / 'agent-solution' /
                        'common/example/multi-react-travel-callbatch-demo')
        self.demo = Path(os.environ.get('FEAT096_DEMO_DIR') or default_demo).resolve()

    def owned(self):
        from full_stack import lifecycle,process_environment,verify_owned_environment
        driver=lifecycle(self.demo)
        pid=driver.owned('mainplan')
        if not pid: raise ValueError('Owned mainplan required for local infrastructure controls')
        env=process_environment(pid)
        try:
            manifest=Path(env['FEAT096_STACK_MANIFEST'])
            owner=json.loads(manifest.read_text())
            if not verify_owned_environment(env,owner,manifest) or not owner.get('infrastructureAcquired'):
                raise ValueError('Owned infrastructure prerequisite mismatch')
        finally:env.clear()
        return driver

    def docker(self,*args):
        self.owned()
        result=subprocess.run(['docker','compose','-f',str(self.demo/'bus/compose.yml'),*args],
            capture_output=True,text=True,timeout=30,check=True)
        return result.stdout

    def admin(self,path,method='GET',body=None):
        token=os.environ.get('RDC_ADMIN_AUTHORIZATION')
        if not token:raise ValueError('RDC_ADMIN_AUTHORIZATION required for real permission mutation')
        headers={'Authorization':token,'X-Tenant-ID':os.environ.get('AGENT_BUS_TENANT','feat096'),
                 'Content-Type':'application/json','Idempotency-Key':'feat096-'+uuid.uuid4().hex}
        request=urllib.request.Request('http://127.0.0.1:18096/v2/authorization/admin'+path,
            data=None if body is None else json.dumps(body).encode(),headers=headers,method=method)
        try:
            with urllib.request.urlopen(request,timeout=8) as response:return json.load(response)
        except urllib.error.HTTPError as error:
            error.close()
            raise ValueError('Real authorization admin request rejected') from None

    def call(self,name,values):
        if name.startswith('auditDependency.'):
            from audit_controls import call
            return call(self,name,values)
        if name == 'identityExpiry' or name.startswith(('identityDependency.','identityRevocation.')):
            from identity_controls import call
            return call(self,name,values)
        if name.startswith('sendBarrier.'):
            key=values['runId']+'-send'
            if name.endswith('.arm'):
                from rocketmq_barrier import Barrier
                from full_stack import process_environment
                from owned_restart import restart
                driver=self.owned()
                env=process_environment(driver.owned('mainplan'))
                try:original=env.get('AGENT_BUS_NAMESERVER','127.0.0.1:19876')
                finally:env.clear()
                if original!='127.0.0.1:19876':raise ValueError('Existing caller transport override')
                barrier=Barrier(values['phase'],values['target'],values['outcome'])
                self.saved[key]={'barrier':barrier,'original':original,'transitions':[]}
                barrier.start()
                restart(driver,self.demo,'mainplan',driver.owned('mainplan'),self.saved[key]['transitions'],
                        nameserver='127.0.0.1:21976')
                return {'runId':values['runId']}
            saved=self.saved.get(key)
            if not saved:return {'hit':False}
            barrier=saved['barrier']
            if name.endswith('.restore'):
                barrier.release.set()
                return {'released':True}
            snapshot=barrier.snapshot()
            if snapshot['errors']:raise ValueError('RocketMQ protocol observation incomplete')
            events=snapshot['events']
            hit=next((e for e in events if e.get('forwarded') and e.get('ackSuppressed')),events[0] if events else {})
            return {**hit,'runId':values['runId'],'physicalSendAttempts':len(events),
                    'attempts':events}
        if name == 'sseConnections':
            instances = {}
            for target, port in zip(('travel-trip','travel-hotel','travel-hotel-alt'),(18192,18193,18194)):
                status, result = self.v.request(f'http://127.0.0.1:{port}/demo/stream-connections')
                if status != 200 or result.get('scope') != 'REAL_A2A_HTTP_RESPONSE' or not isinstance(result.get('opened'),int):
                    raise ValueError('Real A2A stream response counter unavailable')
                instances[target] = result
            return {'opened':sum(row['opened'] for row in instances.values()),'instances':instances}
        if name.startswith('capacitySettings.'):
            from full_stack import process_environment
            from owned_restart import restart
            key = values['runId'] + '-capacity'
            driver = self.owned()
            if name.endswith('.arm'):
                env = process_environment(driver.owned('mainplan'))
                keys = ('BATCH_MAX_CONCURRENCY', 'BATCH_PER_AGENT_QUOTA', 'BATCH_QUEUE_TIMEOUT')
                try:
                    self.saved[key] = {k:env.get(k) for k in keys}
                finally:
                    env.clear()
                limits = dict(zip(keys, (int(values.get('maxConcurrency',2)),
                                        int(values.get('perAgentQuota',2)),3000)))
                restart(driver, self.demo, 'mainplan', driver.owned('mainplan'), [], capacity=limits)
            elif name.endswith('.restore'):
                original = self.saved.get(key)
                if original is not None:
                    restart(driver, self.demo, 'mainplan', driver.owned('mainplan'), [], capacity=original)
                    self.saved.pop(key)
            return self.call('capacityConfiguration', values)
        if name == 'capacityActivity':
            counts = self.v.execution_counts()
            selected = values.get('targets') or list(counts)
            rows = {t:counts[t] for t in selected}
            # The held beforeInvoke gate witnesses concurrent real invocations.
            # Only waiting counts are used; afterInvoke is not a completion ledger.
            if any(r.get('controlId') != values['runId'] or r.get('holdTimeouts',0) for r in rows.values()):
                raise ValueError('Capacity gate ownership or bounded window lost')
            return {'active':sum(r['waiting'] for r in rows.values()), 'targets':rows,
                    'observedAtMillis':int(time.time()*1000)}
        if name.startswith('calleeVerifyBarrier.'):
            run, target = values['runId'], values['target']
            url = 'http://127.0.0.1:18098/_demo/identity-request-gate'
            if name.endswith('.observe'):
                status, body = self.v.request('http://127.0.0.1:18098/_demo/observations')
                gate = body.get('requestGate', {})
                if status != 200 or gate.get('id') != run or gate.get('target') != target:
                    raise ValueError('Owned identity request gate unavailable')
                return {'runId': run, 'target': target, 'hits': gate['hits'],
                        'expiresAt': gate['expiresAt'], 'released': gate['released']}
            status, body = self.v.request(url, {'id':run, 'target':target,
                'action':'hold' if name.endswith('.arm') else 'release'})
            if status != 200 or body.get('configured') is not True:
                raise ValueError('Identity request gate configuration failed')
            return {'runId':run}
        if name.startswith('permissionDeny.'):
            run,target=values['runId'],values['target']
            path='/agents/travel-mainplan/callable-agents'
            if name.endswith('.arm'):
                self.owned()
                if run in self.saved:return {'alreadyArmed':True}
                original=self.admin(path)
                entries=original.get('entries')
                if not isinstance(entries,list) or not any(e.get('agentId')==target for e in entries):
                    raise ValueError('Target must have a direct caller grant in isolated test baseline')
                # Group grants could independently allow the same target. Do not
                # silently delete them: observe the effective real deny below.
                self.saved[run]={'path':path,'original':original,'target':target}
                try:
                    self.admin(path,'PUT',{'entries':[e for e in entries if e.get('agentId')!=target],
                                          'expectedRevision':original['revision']})
                except Exception:
                    # A lost HTTP response is ambiguous; retain the snapshot so
                    # finally can restore a write that may have reached RDC.
                    raise
                return {'runId':run,'target':target}
            if name.endswith('.restore'):
                original=self.saved.get(run)
                if original:
                    current=self.admin(path)
                    expected=[e for e in original['original']['entries'] if e.get('agentId')!=target]
                    if current.get('entries')==original['original']['entries']:
                        self.saved.pop(run,None)
                        return {'restored':True}
                    if current.get('entries')!=expected:
                        raise ValueError('Permission changed by another owner; refusing overwrite')
                    self.admin(path,'PUT',{'entries':original['original']['entries'],
                                          'expectedRevision':current['revision']})
                    self.saved.pop(run,None)
                return {'restored':True}
            headers=self.v.identity_headers()
            status,result=self.v.request('http://127.0.0.1:18096/v2/authorization/invocations:check',
                {'requestId':run+'-control','callerAgentId':'travel-mainplan','targetAgentIds':[target],
                 'conversationId':run,'operation':'SendMessage'},
                {**headers,'X-Tenant-ID':os.environ.get('AGENT_BUS_TENANT','feat096')})
            rows=result.get('results',[])
            denied=status==200 and result.get('allAllowed') is False and len(rows)==1 and (
                rows[0].get('agentId')==target and rows[0].get('allowed') is False
                and rows[0].get('code')=='CALLER_NOT_AUTHORIZED')
            return {'runId':run,'target':target,'permission':'DENY' if denied else 'NOT_DENIED',
                    'hits':int(denied),'decisionId':result.get('decisionId')}
        if name=='consumerOffsets':
            topic,group=values['topic'],values['group']
            if not topic.startswith('ascend_bus_') or not group.startswith(('runtime-','feat096-')):
                raise ValueError('Consumer outside demo scope')
            output=self.docker('exec','-T','broker','sh','mqadmin','consumerProgress',
                '-n','127.0.0.1:19876','-g',group,'-t',topic)
            rows=[]
            for line in output.splitlines():
                parts=line.split()
                if parts and parts[0]==topic and len(parts)>=5:
                    rows.append({'topic':topic,'group':group,'queue':int(parts[2]),
                                 'brokerOffset':int(parts[3]),'consumerOffset':int(parts[4])})
            if not rows:raise ValueError('No real Broker offsets observed')
            return {'queues':rows,'observedAtMillis':int(time.time()*1000)}
        if name=='capacityConfiguration':
            from full_stack import process_environment
            driver=self.owned()
            env=process_environment(driver.owned('mainplan'))
            try:
                return {'maxConcurrency':int(env.get('BATCH_MAX_CONCURRENCY','16')),
                        'perAgentQuota':int(env.get('BATCH_PER_AGENT_QUOTA','16')),
                        'queueTimeoutMillis':int(env.get('BATCH_QUEUE_TIMEOUT','30000')),
                        'processId':driver.owned('mainplan')}
            finally:env.clear()
        if name=='replicaExecutions':
            agent=values['agentId']
            headers={'Authorization':'Bearer '+os.environ.get('RDC_REGISTRY_TOKEN','feat096-local-registry-token'),
                     'X-Tenant-ID':os.environ.get('AGENT_BUS_TENANT','feat096')}
            status,result=self.v.request('http://127.0.0.1:18096/v2/agents/'+agent+'/instances',headers=headers)
            if status!=200:raise ValueError('Registry instances unavailable')
            instances=[]
            for row in result.get('instances',[]):
                resolved_status, resolved=self.v.request('http://127.0.0.1:18096/v2/route-handle:resolve',
                    {'routeHandle':row.get('routeHandle')},headers)
                if resolved_status!=200 or resolved.get('instanceId')!=row.get('instanceId'):
                    raise ValueError('Actual instance route resolution unavailable')
                endpoint=resolved.get('endpointUrl')
                if not endpoint:raise ValueError('Registered instance public endpoint missing')
                from urllib.parse import urlsplit
                url=urlsplit(endpoint)
                if url.hostname not in {'127.0.0.1','localhost'}:raise ValueError('Replica outside local demo')
                status,count=self.v.request(f'{url.scheme}://{url.netloc}/demo/execution')
                if status!=200:raise ValueError('Replica execution observer unavailable')
                instances.append({'instanceId':row['instanceId'],'ready':row.get('health')=='ONLINE',
                                  'invoked':count['invoked'],'processId':count['processId']})
            return {'instances':instances}
        if name.startswith('rdcDatabase.'):
            from database_controls import call
            return call(self,name,values)
        raise ValueError('Unknown local operation')

    def close(self):
        """Restore caller transport before closing the in-process Broker proxy."""
        for key,saved in list(self.saved.items()):
            if not key.endswith('-send'):continue
            from owned_restart import restart
            saved['barrier'].release.set()
            try:
                driver=self.owned()
                restart(driver,self.demo,'mainplan',driver.owned('mainplan'),saved['transitions'],
                        nameserver=saved['original'])
            finally:
                saved['barrier'].close()
                self.saved.pop(key,None)
