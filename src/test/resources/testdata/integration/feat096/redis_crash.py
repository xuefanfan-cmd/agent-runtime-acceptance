"""Real Redis SIGKILL/restart at an explicit durable RDB recovery point."""
import json
import select
import subprocess
import sys
import time
from case_runtime import Case, require, wait_for, no_invoke
from redis_controls import Redis


def run(s,v,name,output):
    with Case(s,v,name,output) as c:
        c.baseline()
        redis=Redis(c.binding.local)
        submitted=c.submit(timeout=240000)
        original=c.await_query(submitted,lambda q:q.get('outcome')=='ALL_SUCCEEDED',260)
        require(original.get('outcome')=='ALL_SUCCEEDED','Successful durable batch required')
        admitted_before=int(time.time()*1000)
        require(redis.call('SAVE')=='OK','Explicit Redis durable recovery point unavailable')
        point={'lastSaveSeconds':int(redis.call('LASTSAVE')),'observedAtMillis':int(time.time()*1000),
               'runId':redis.info('server').get('run_id'),'variant':'completed-batch-before-explicit-RDB-save'}
        require(point['runId'],'Actual Redis server identity required')
        c.evidence.update(recoveryPoint=point,completedObservedAtMillis=admitted_before)
        before=v.execution_counts()
        checkpoint=s.broker('checkpoint')
        compose=['docker','compose','-f',str(s.ROOT/'bus/compose.yml')]
        # Restart guard survives a killed probe and never removes data volumes.
        code="""import json,select,subprocess,sys
print('R',flush=True)
select.select([sys.stdin],[],[],45)
subprocess.run(json.loads(sys.argv[1])+['start','redis'],stdout=subprocess.DEVNULL,timeout=25)
"""
        guard=subprocess.Popen([sys.executable,'-c',code,json.dumps(compose)],stdin=subprocess.PIPE,
                               stdout=subprocess.PIPE,stderr=subprocess.DEVNULL)
        try:
            require(select.select([guard.stdout],[],[],5)[0] and guard.stdout.read(1)==b'R',
                    'Redis crash restoration guard unavailable')
            c.binding.local.docker('kill','-s','SIGKILL','redis')
        finally:
            guard.stdin.close()
            guard.wait(timeout=30)
            guard.stdout.close()
        def ready():
            try:return redis.call('PING')=='PONG'
            except subprocess.CalledProcessError:return False
        require(wait_for(ready,bool,20),'Redis did not recover')
        after_server=redis.info('server')
        c.check('realRedisProcessReplaced',bool(after_server.get('run_id')) and after_server['run_id']!=point['runId'])
        c.restart_caller()
        query=c.query(submitted)
        scan=s.broker('scan',checkpoint=checkpoint)
        require(scan.get('complete') is True,'Crash recovery observation incomplete')
        c.check('durablePointPreservesOriginal',query==original)
        c.check('completedWorkNotReplayed',not any(e['topic'].endswith(('_req','_deliver')) for e in scan['events']))
        c.check('noRepeatedBusiness',no_invoke(before,v.execution_counts()))
        c.evidence['recoveryEvents']=scan['events']
        c.finish()
