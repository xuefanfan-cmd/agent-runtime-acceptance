"""Prepare an actual single-target deny and restore the caller grant afterward."""
import uuid
from deployment_controls import LocalControls
from missing_identity import run_missing
from journey import save_safe
import json


def run(s,v,name,output):
    v.IDENTITY_MODE='real'
    v.identity_headers()
    local=LocalControls(v)
    variables={'runId':'deny-'+uuid.uuid4().hex,'target':s.TARGETS[1],'role':'relay'}
    try:
        local.call('permissionDeny.arm',variables)
        observed=local.call('permissionDeny.observe',variables)
        if observed.get('permission')!='DENY':
            raise ValueError('Isolated direct permission revocation did not deny target')
        run_missing(s,v,name,output)
    finally:
        try:
            local.call('permissionDeny.restore',variables)
        except Exception:
            evidence=json.loads(output.read_text()) if output.exists() else {'case':name}
            evidence.update(passed=False,permissionRestoreFailed=True)
            save_safe(output,evidence,'')
            raise
