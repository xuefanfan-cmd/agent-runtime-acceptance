"""Controls for the explicitly owned real Keycloak; no synthetic decisions."""
import json
import os
from pathlib import Path
import select
import subprocess
import sys
import secrets
import uuid
from urllib.parse import urlencode
from urllib.request import Request, urlopen


def admin_authorization():
    manifest=json.loads(Path(os.environ['FEAT096_IDENTITY_MANIFEST']).read_text())
    info=json.loads(subprocess.check_output(['docker','inspect',manifest['containerId']]))[0]
    if info['Config']['Labels'].get('feat096.owner')!='adapters-1116':
        raise ValueError('Owned identity administrator required')
    env=dict(item.split('=',1) for item in info['Config']['Env'] if '=' in item)
    form=urlencode({'grant_type':'password','client_id':'admin-cli',
        'username':env['KC_BOOTSTRAP_ADMIN_USERNAME'],'password':env['KC_BOOTSTRAP_ADMIN_PASSWORD']}).encode()
    base=os.environ['RDC_IAM_ISSUER'].split('/realms/')[0]
    with urlopen(Request(base+'/realms/master/protocol/openid-connect/token',data=form,
            headers={'Content-Type':'application/x-www-form-urlencoded'}),timeout=8) as r:
        result='Bearer '+json.load(r)['access_token']
    from journey import register_secret
    register_secret(result)
    return result


def secondary_identity(case):
    """Create a real second subject with independently verified same permissions."""
    owner=case.binding.local
    owner.owned()
    issuer=os.environ['RDC_IAM_ISSUER']
    admin=issuer.replace('/realms/','/admin/realms/')
    headers={'Authorization':admin_authorization(),
             'Content-Type':'application/json'}
    username='scope-'+uuid.uuid4().hex
    password=secrets.token_urlsafe(30)
    payload={'username':username,'enabled':True,'emailVerified':True,'firstName':'Test','lastName':'Scope',
        'email':username+'@example.invalid','realmRoles':['authz-admin','authz-checker'],
        'credentials':[{'type':'password','value':password,'temporary':False}]}
    with urlopen(Request(admin+'/users',data=json.dumps(payload).encode(),headers=headers),timeout=8) as r:
        location=r.headers['Location']
    uid=location.rsplit('/',1)[1]
    def remove():
        headers['Authorization']=admin_authorization()
        with urlopen(Request(admin+'/users/'+uid,headers=headers,method='DELETE'),timeout=8):pass
    case.restorers.append(remove)
    form=urlencode({'grant_type':'password','client_id':os.environ['RDC_IAM_CLIENT_ID'],
        'client_secret':os.environ['RDC_IAM_CLIENT_SECRET'],'username':username,'password':password}).encode()
    with urlopen(Request(issuer+'/protocol/openid-connect/token',data=form,
            headers={'Content-Type':'application/x-www-form-urlencoded'}),timeout=8) as r:
        token='Bearer '+json.load(r)['access_token']
    from journey import register_secret
    register_secret(token)
    owner.admin('/users:sync','POST',{'mode':'INCREMENTAL','iamDomain':issuer.rsplit('/',1)[1],
        'users':[{'userId':uid,'displayName':'FEAT096 second subject','status':'ACTIVE'}],'removedUserIds':[]})
    path='/users/'+uid+'/roles'
    original=owner.admin(path)
    owner.admin(path,'PUT',{'entries':[{'roleId':'feat096-traveler'}],'expectedRevision':original['revision']})
    status,response=case.v.request('http://127.0.0.1:18096/v2/authorization/invocations:check',
        {'callerAgentId':'travel-mainplan','targetAgentIds':case.targets,'conversationId':case.id,'operation':'SendMessage'},
        {'x-user-id':uid,'x-origin-authorization':token,'X-Tenant-ID':'feat096'})
    from case_runtime import require
    require(status==200 and response.get('allAllowed') is True,
            'Second real subject positive permission control failed')
    case.evidence['secondaryIdentityControl']={'userId':uid,'httpStatus':status,'allAllowed':True,
        'decisionId':response.get('decisionId')}
    return uid,token


def issue_short():
    # Dedicated client has a 60-second access-token lifetime, configured by the
    # owned realm administrator. Do not reinterpret an unsigned JWT as trusted.
    form=urlencode({'grant_type':'password','client_id':'feat096-short',
        'client_secret':os.environ['FEAT096_SHORT_CLIENT_SECRET'],
        'username':'feat096-user','password':os.environ['FEAT096_USER_PASSWORD']}).encode()
    with urlopen(Request(os.environ['RDC_IAM_ISSUER']+'/protocol/openid-connect/token',
            data=form,headers={'Content-Type':'application/x-www-form-urlencoded'}),timeout=8) as r:
        return 'Bearer '+json.load(r)['access_token']


def introspect(token):
    issuer = os.environ['RDC_IAM_ISSUER']
    if not issuer.startswith('http://127.0.0.1:18396/realms/feat096-adapters'):
        raise ValueError('Owned identity issuer required')
    form = urlencode({'token': token.removeprefix('Bearer '),
        'client_id': os.environ['RDC_IAM_CLIENT_ID'],
        'client_secret': os.environ['RDC_IAM_CLIENT_SECRET']}).encode()
    with urlopen(Request(issuer+'/protocol/openid-connect/token/introspect', data=form,
            headers={'Content-Type':'application/x-www-form-urlencoded'}), timeout=8) as response:
        return json.load(response)


def call(owner, name, values):
    run = values['runId']
    if name.startswith('identityRevocation.'):
        owner.owned()
        url = os.environ['RDC_IAM_ISSUER'].replace('/realms/','/admin/realms/')+'/users/'+os.environ['RDC_USER_ID']
        headers={'Authorization':admin_authorization(),
                 'Content-Type':'application/json'}
        from journey import register_secret
        register_secret(headers['Authorization'])
        key=run+'-revocation'
        if name.endswith('.arm'):
            with urlopen(Request(url,headers=headers),timeout=8) as r: current=json.load(r)
            if current.get('enabled') is not True:
                raise ValueError('Owned user not initially enabled')
            owner.saved[key]={'before':owner.v.rdc_observations()}
            with urlopen(Request(url,headers=headers,data=b'{"enabled":false}',method='PUT'),timeout=8): pass
            return {'runId':run,'identityDisabled':True}
        if name.endswith('.restore'):
            if key in owner.saved:
                with urlopen(Request(url,headers=headers,data=b'{"enabled":true}',method='PUT'),timeout=8): pass
                owner.saved.pop(key)
            return {'restored':True}
        delta=owner.v.rdc_delta(owner.saved[key]['before'],owner.v.rdc_observations())
        rows=[e for e in delta['callee'] if e.get('path','').endswith('/identities:verify')
              and e.get('httpStatus')==401]
        return {'runId':run,'hits':len(rows),'identityDisabled':True}
    if name == 'identityExpiry':
        result = introspect(os.environ.get('FEAT096_EXPECTED_AUTHORIZATION') or os.environ['RDC_USER_AUTHORIZATION'])
        if result.get('active') is not True or result.get('sub') != values['userId']:
            raise ValueError('Issuer did not validate requested identity')
        return {'verifiedByIssuer':True, 'expiresAtMillis':int(result['exp'])*1000,
                'userId':result['sub'], 'source':'Keycloak RFC7662 introspection'}
    key = run+'-iam'
    if name.endswith('.arm'):
        owner.owned()
        manifest = Path(os.environ['FEAT096_IDENTITY_MANIFEST'])
        state = json.loads(manifest.read_text())
        container = state['containerId']
        info = json.loads(subprocess.check_output(['docker','inspect',container]))[0]
        if (state['state'] != 'ready' or info['Name'] != '/' + state['keycloak']
                or info['Config']['Labels'].get('feat096.owner') != 'adapters-1116'
                or info['State']['Paused']):
            raise ValueError('Identity ownership/readiness mismatch')
        code = "import select,subprocess,sys;print('R',flush=True);select.select([sys.stdin],[],[],100);subprocess.run(['docker','unpause',sys.argv[1]],stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL,timeout=20)"
        guard = subprocess.Popen([sys.executable,'-c',code,container],stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,stderr=subprocess.DEVNULL)
        if not select.select([guard.stdout],[],[],5)[0] or guard.stdout.read(1)!=b'R':
            guard.stdin.close()
            raise ValueError('Identity restoration guard failed')
        owner.saved[key] = {'guard':guard,'container':container,'before':owner.v.rdc_observations()}
        subprocess.run(['docker','pause',container],capture_output=True,check=True,timeout=15)
        return {'runId':run,'containerPaused':True}
    saved = owner.saved.get(key)
    if name.endswith('.restore'):
        if saved:
            subprocess.run(['docker','unpause',saved['container']],capture_output=True,check=True,timeout=15)
            saved['guard'].stdin.close()
            saved['guard'].wait(timeout=25)
            saved['guard'].stdout.close()
            owner.saved.pop(key)
        return {'restored':True}
    delta = owner.v.rdc_delta(saved['before'],owner.v.rdc_observations())
    rows = [e for group in delta.values() for e in group
            if e.get('path','').endswith(('/invocations:check','/identities:verify'))
            and e.get('code') == 'IAM_UNAVAILABLE']
    return {'runId':run,'hits':len(rows),'containerPaused':True}
