"""Automatically select and restore bounded TTL for the existing real expiry case."""
from full_stack import process_environment
from owned_restart import restart
from approvals import run_approval
from journey import save_safe
import json


def run(s,v,output):
    driver=s.lifecycle_driver
    env=process_environment(driver.owned('relay'))
    try:original=int(env.get('DEMO_APPROVAL_TTL_SECONDS','1800'))
    finally:env.clear()
    transitions=[]
    try:
        restart(driver,s.ROOT,'relay',driver.owned('relay'),transitions,approval_ttl=10)
        run_approval(s,v,'approvalExpired',output)
    finally:
        restored=False
        try:
            restart(driver,s.ROOT,'relay',driver.owned('relay'),transitions,approval_ttl=original)
            restored=True
        finally:
            evidence=json.loads(output.read_text()) if output.exists() else {'case':'approvalExpired','passed':False}
            evidence.update(ttlTransitions=transitions,ttlRestored=restored)
            if not restored:evidence['passed']=False
            save_safe(output,evidence,'')
