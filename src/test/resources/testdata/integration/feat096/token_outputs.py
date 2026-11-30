"""Inspect actual real-model request bytes, original results and local logs in memory."""
import json,time
from urllib.parse import urlsplit
from case_runtime import Case,require
from full_stack import process_environment
from owned_restart import restart
from model_observer import ModelObserver

def run(s,v,name,output):
    with Case(s,v,name,output) as c:
        driver=s.lifecycle_driver
        from audit_wire_observer import AuditObserver
        audit=AuditObserver(c.token);audit.start();c.restorers.append(audit.close)
        transitions=c.evidence.setdefault('transitions',[])
        c.restorers.append(lambda:restart(driver,s.ROOT,'rdc',driver.owned('rdc'),transitions,database_port=15496))
        restart(driver,s.ROOT,'rdc',driver.owned('rdc'),transitions,database_port=15497)
        env=process_environment(driver.owned('trip'))
        try:original=env['LLM_API_BASE']
        finally:env.clear()
        parsed=urlsplit(original)
        observer=ModelObserver(parsed.scheme+'://'+parsed.netloc,c.token)
        observer.start();c.restorers.append(observer.close)
        transitions=c.evidence.setdefault('transitions',[])
        c.restorers.append(lambda:restart(driver,s.ROOT,'trip',driver.owned('trip'),transitions,model_base=original))
        restart(driver,s.ROOT,'trip',driver.owned('trip'),transitions,model_base='http://127.0.0.1:18298'+parsed.path)
        c.before=v.execution_counts();c.baseline()
        starts={str(p):p.stat().st_size for p in (s.ROOT/'.run').glob('*.log')}
        accepted=c.submit(targets=c.targets[:1],timeout=240000)
        result=c.await_finished(accepted,260)
        require(not result.get('failure') and (result.get('result') or {}).get('outcome')=='ALL_SUCCEEDED',
            'Actual successful model call required')
        with c.control('permissionDeny',target=c.targets[0],role='relay'):
            rejected=c.submit(targets=c.targets[:1])
            denied=c.await_finished(rejected,75)
            requests=[e for e in c.scan() if e.get('parentInvocationId')==rejected['parentInvocationId']
                and e.get('phase')=='DIRECT' and e['topic'].endswith('_req')]
            ids={e.get('correlationId') for e in requests}
            verdicts=[e for e in c.scan() if e.get('correlationId') in ids and e.get('allowed') is False]
            c.evidence['actualDeniedVerdicts']=verdicts
            require(denied.get('finished') is True and bool(verdicts) and
                not any(e['topic'].endswith('_deliver') and e.get('correlationId') in ids for e in c.scan()),
                'Actual denied outcome required')
        counters=observer.snapshot();c.evidence['actualModelOutputCounters']=counters
        require(counters['modelRequests']>0 and counters['transportErrors']==0,'Real model byte observation required')
        tokens=[c.token.encode(),c.token.removeprefix('Bearer ').encode()];hits=0
        for p in (s.ROOT/'.run').glob('*.log'):
            with p.open('rb') as stream:
                stream.seek(starts.get(str(p),0));tail=b''
                while block:=stream.read(65536):
                    data=tail+block;hits+=int(any(t in data for t in tokens));tail=data[-max(map(len,tokens)):]
        raw=json.dumps([result,denied,c.query(accepted),c.query(rejected)]).encode()
        c.evidence['logTokenMatchChunks']=hits
        c.check('tokenAbsentFromLogs',hits==0)
        c.check('tokenAbsentFromRealModelRequest',counters['modelTokenMatches']==0)
        c.check('tokenAbsentFromPublicResults',not any(t in raw for t in tokens))
        audit_counts=audit.snapshot();c.evidence['actualAuditWriteCounters']=audit_counts
        require(audit_counts['auditRecords']>0 and audit_counts['protocolErrors']==0,
            'Actual audit INSERT parameter frames required')
        c.check('tokenAbsentFromRealAuditWrites',audit_counts['auditTokenMatches']==0)
        c.finish()
