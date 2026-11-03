#!/usr/bin/env python3
"""Provision the controlled test scope through official APIs; never prints credentials."""
import hashlib
import json
import os
from pathlib import Path
import urllib.request
import urllib.error

ROOT=Path(__file__).resolve().parents[1]
STATE=ROOT/'.local/v2-runtime'
identity=json.loads((STATE/'service-identity.json').read_text())
opener=urllib.request.build_opener(urllib.request.ProxyHandler({}))
def request(method,path,body=None,token=None):
    headers={'Content-Type':'application/json'}
    if token:headers['Authorization']='Bearer '+token
    req=urllib.request.Request('http://127.0.0.1:18104'+path,method=method,headers=headers,data=None if body is None else json.dumps(body).encode())
    try:
        with opener.open(req,timeout=45) as response:return json.load(response)
    except urllib.error.HTTPError as e:
        raise SystemExit(f'Official provisioning failed: {method} {path} HTTP {e.code}; not automatically retried') from None

token=request('POST','/api/auth/login',{'username':'studio-test-admin','password':identity['bootstrapPassword']})['token']
output=STATE/'official-integration.json'
if output.exists():
    config=json.loads(output.read_text());config['token']=token
else:
    scope={'tenantId':'controlled-test','workspaceId':'controlled-test','officialTenant':'default','officialNamespace':'studio-'+hashlib.sha256(b'controlled-test/controlled-test').hexdigest()[:24]}
    request('POST','/api/v1/namespaces',{'name':scope['officialNamespace'],'displayName':'Agent Studio isolated test'},token)
    agent=json.loads((STATE/'platform-smoke.json').read_text())['agentId']
    model={'id':'controlled-model','revision':'1','tenantId':'controlled-test','workspaceId':'controlled-test','configuration':{'baseUrl':'http://127.0.0.1:18107/v1','modelName':'controlled-model','credentialRef':'CONTROLLED_MODEL_KEY'}}
    binding={'id':'orders','revision':'1','tenantId':'controlled-test','workspaceId':'controlled-test','applicationId':agent,'url':'http://127.0.0.1:18105/mcp/orders/1','tools':['lookup_order']}
    config={'profile':'controlled-test-only','baseUrl':'http://127.0.0.1:18104','token':token,'scopes':[scope],'resources':{'models':[model],'mcpBindings':[binding]}}
if not config.get('resourceScope'):
    scope=config['scopes'][0]
    query='?tenant='+scope['officialTenant']+'&namespace='+scope['officialNamespace']
    env=request('POST','/api/environments'+query,{'name':'Agent Studio controlled environment','type':'local','config':{}},token)
    vault=request('POST','/api/vaults'+query,{'displayName':'Agent Studio controlled MCP consumption'},token)
    request('POST','/api/vaults/'+vault['id']+'/credentials'+query,{'type':'static_bearer','label':'controlled read-only MCP','target':'orders','secret':identity['mcpConsumerToken']},token)
    config['resources'].update({'environmentId':env['id'],'vaultIds':[vault['id']]})
    config['resourceScope']=scope['officialNamespace']
config.update({'runtimeBaseUrl':'http://127.0.0.1:18102','internalToken':identity['internal']})
temporary=output.with_suffix('.new')
with os.fdopen(os.open(temporary,os.O_CREAT|os.O_EXCL|os.O_WRONLY,0o600),'w') as stream:json.dump(config,stream)
temporary.replace(output)
print('Controlled official scope and pinned resource references prepared; credentials remain private')
