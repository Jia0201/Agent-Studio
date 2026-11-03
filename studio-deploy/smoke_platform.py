#!/usr/bin/env python3
"""Explicit controlled configuration test against the locally started MySQL-backed Java API."""
import json
from pathlib import Path
import uuid
import urllib.request
import urllib.error
import time

root=Path(__file__).resolve().parents[1]
state=root/'.local/v2-runtime'
token=json.loads((state/'service-identity.json').read_text())['platformToken']
definition={'schemaVersion':'agent-definition/1','name':'受控联调客服','entryMemberKey':'main','members':[{'key':'main','name':'客服','model':None,'systemPrompt':'','parameters':{'temperature':0},'skills':[],'mcpBindings':[],'allowTargets':[]}],'limits':{'maxIterations':4,'timeoutMs':30000}}
evidence={'profile':'controlled-test','storage':'remote-mysql','requests':[]}
opener=urllib.request.build_opener(urllib.request.ProxyHandler({}))
def request(method,path,body=None,key=None,auth=token,expected=200):
    headers={'Content-Type':'application/json','Authorization':'Bearer '+auth}
    if key:headers['Idempotency-Key']=key
    started=time.monotonic()
    req=urllib.request.Request('http://127.0.0.1:18100'+path,method=method,headers=headers,data=None if body is None else json.dumps(body).encode())
    try:
        with opener.open(req,timeout=15) as response:status,raw=response.status,response.read()
    except urllib.error.HTTPError as error:status,raw=error.code,error.read()
    evidence['requests'].append({'method':method,'path':path,'status':status,'durationMs':round((time.monotonic()-started)*1000)})
    assert status==expected, f'{method} {path}: {status}, expected {expected}'
    return json.loads(raw)
key=str(uuid.uuid4())
created=request('POST','/v2/agents',definition,key,expected=201)
assert created==request('POST','/v2/agents',definition,key,expected=201)
definition['name']='受控联调客服修改'
request('POST','/v2/agents',definition,key,expected=409)
agent=created['id']
saved=request('PUT',f'/v2/agents/{agent}?expectedRevision=1',definition,str(uuid.uuid4()))
assert saved['revision']=='2'
old=request('GET',f'/v2/agents/{agent}/revisions/1')
assert old['definition']['name']=='受控联调客服'
assert old['definition']['members'][0]['parameters']['temperature']==0
request('GET',f'/v2/agents/{agent}',auth='invalid',expected=401)
evidence['agentId']=agent
evidence['result']='pass'
path=state/'platform-smoke.json'
path.write_text(json.dumps(evidence,ensure_ascii=False,indent=2))
print(json.dumps(evidence,ensure_ascii=False,indent=2))
