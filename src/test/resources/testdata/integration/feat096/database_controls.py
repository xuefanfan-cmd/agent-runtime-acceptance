"""Fail only actual authorization SELECTs in this run's isolated PostgreSQL database.

Use a bounded table lock and cancel blocked SELECT sessions. Do not read or
modify product records/schema; verdicts are independently observed over HTTP.
"""
import json
import os
import subprocess
import time


def call(owner, name, values):
    run, key = values['runId'], values['runId']+'-authorization-db'
    if name.endswith('.arm'):
        from full_stack import process_environment
        driver = owner.owned()
        env = process_environment(driver.owned('mainplan'))
        try: database = env.get('DEMO_RDC_DATABASE')
        finally: env.clear()
        if database not in {'feat096_adapters_1116', 'feat096_regression_1117',
                            'feat096_regression_1118', 'feat096_regression_1119', 'feat096_regression_1120'}:
            raise ValueError('Authorization database fault requires this run isolated database')
        command = ['docker','compose','-f',str(owner.demo/'bus/compose.yml'),
                   'exec','-T','postgres','psql','-X','-A','-t','-v','ON_ERROR_STOP=1',
                   '-U','feat096','-d',database]
        lock = subprocess.Popen(command+['-c',
            "BEGIN; SET LOCAL lock_timeout='3s'; LOCK TABLE authz_user IN ACCESS EXCLUSIVE MODE; SELECT pg_sleep(95); ROLLBACK;"],
            stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
        owner.saved[key] = {'lock':lock,'command':command,'before':owner.v.rdc_observations(),
                            'deadline':time.monotonic()+90,'canceled':0,'stop':False}
        saved = owner.saved[key]
        check = "SELECT count(*) FROM pg_locks l JOIN pg_class c ON c.oid=l.relation WHERE c.relname='authz_user' AND l.mode='AccessExclusiveLock' AND l.granted;"
        for _ in range(20):
            result = subprocess.check_output(command+['-c',check],text=True,timeout=5).strip()
            if result == '1': break
            if lock.poll() is not None: raise ValueError('Authorization read lock failed')
            time.sleep(.1)
        else: raise ValueError('Authorization read lock not witnessed')
        import threading
        def cancel():
            sql = "SELECT pg_cancel_backend(pid) FROM pg_stat_activity WHERE datname=current_database() AND pid<>pg_backend_pid() AND wait_event_type='Lock' AND query ILIKE 'SELECT status FROM authz_user%';"
            try:
                while not saved['stop'] and time.monotonic()<saved['deadline']:
                    result=subprocess.check_output(command+['-c',sql],text=True,timeout=5)
                    saved['canceled'] += result.splitlines().count('t')
                    time.sleep(.2)
            except Exception:
                saved['error']='Authorization read cancellation monitor failed'
        saved['thread']=threading.Thread(target=cancel,daemon=True)
        saved['thread'].start()
        return {'runId':run,'authorizationReadLockHeld':True}
    saved = owner.saved.get(key)
    if name.endswith('.restore'):
        if saved:
            saved['stop']=True
            if saved.get('thread'):
                saved['thread'].join(timeout=8)
            # Cancel only our lock-holder statement; transaction rolls back.
            sql="SELECT pg_cancel_backend(pid) FROM pg_stat_activity WHERE datname=current_database() AND query LIKE 'BEGIN; SET LOCAL lock_timeout=%' AND query LIKE '%LOCK TABLE authz_user IN ACCESS EXCLUSIVE MODE%' AND pid<>pg_backend_pid();"
            subprocess.run(saved['command']+['-c',sql],capture_output=True,check=True,timeout=8)
            saved['lock'].wait(timeout=10)
            owner.saved.pop(key)
        return {'restored':True}
    delta=owner.v.rdc_delta(saved['before'],owner.v.rdc_observations())
    rows=[e for group in delta.values() for e in group if e.get('code')=='RDC_UNAVAILABLE' and e.get('path','').endswith('/invocations:check')]
    return {'runId':run,'hits':len(rows),'actualAuthorizationReadCancellations':saved['canceled'],
            'monitorError':saved.get('error')}
