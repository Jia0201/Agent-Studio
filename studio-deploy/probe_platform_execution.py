#!/usr/bin/env python3
"""Real Java platform -> official Service -> Java MCP controlled integration. No UI claim."""
import atexit
import argparse
import datetime
import hashlib
import json
import subprocess
import time
import urllib.error
import urllib.request
import uuid
from pathlib import Path

args=argparse.ArgumentParser(description=__doc__);args.add_argument('--existing-version',action='store_true',help='Use the current fixed controlled configuration without creating a new revision');options=args.parse_args()
ROOT=Path(__file__).resolve().parents[1];STATE=ROOT/'.local/v2-runtime'
token=json.loads((STATE/'service-identity.json').read_text())['platformToken']
agent=json.loads((STATE/'platform-smoke.json').read_text())['agentId']
attempt=uuid.uuid4().hex;marker='platform-probe-'+attempt
report={'profile':'controlled-model-and-read-only-mcp','result':'incomplete','startedAt':datetime.datetime.now(datetime.timezone.utc).isoformat(),'gitHead':subprocess.check_output(['git','rev-parse','HEAD'],cwd=ROOT,text=True).strip(),'probeSha256':hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),'requests':[]}
(STATE/'evidence').mkdir(exist_ok=True)
def persist():
    data=json.dumps(report,ensure_ascii=False,indent=2)
    (STATE/'evidence'/('platform-'+attempt+'.json')).write_text(data)
    (STATE/'platform-execution-probe.json').write_text(data)
atexit.register(persist)
opener=urllib.request.build_opener(urllib.request.ProxyHandler({}))
def request(method,path,body=None,key=None,expected=200):
    headers={'Authorization':'Bearer '+token,'Content-Type':'application/json'}
    if key:headers['Idempotency-Key']=key
    req=urllib.request.Request('http://127.0.0.1:18100'+path,method=method,headers=headers,data=None if body is None else json.dumps(body).encode())
    started=time.monotonic()
    try:
        with opener.open(req,timeout=90) as response:status,raw=response.status,response.read()
    except urllib.error.HTTPError as e:status,raw=e.code,e.read()
    report['requests'].append({'path':path,'method':method,'status':status,'durationMs':round((time.monotonic()-started)*1000)})
    value=json.loads(raw)
    assert status==expected,f'{method} {path}: HTTP {status}, error={value.get("error") if isinstance(value,dict) else "unexpected response"}'
    return value
current=request('GET','/v2/agents/'+agent)
definition=current['definition'];definition['name']='受控订单客服'
definition['members'][0].update({'name':'订单客服','model':{'id':'controlled-model','revision':'1'},'systemPrompt':'使用已授权的订单查询工具回答问题。','parameters':{'temperature':0,'top_p':0,'max_tokens':0},'mcpBindings':[{'id':'orders','revision':'1'}]})
if options.existing_version:
    saved=current
    actual=saved['definition']['members'][0]
    assert actual['model']=={'id':'controlled-model','revision':'1'} and actual['mcpBindings']==[{'id':'orders','revision':'1'}], 'Existing controlled configuration required'
else:
    saved=request('PUT','/v2/agents/'+agent+'?expectedRevision='+current['revision'],definition,'save-'+attempt)
report['agentId']=agent;report['configurationRevision']=saved['revision'];report['configurationSha256']=saved['contentSha256']
print('Existing fixed controlled configuration selected' if options.existing_version else 'Configuration persisted in Java platform/MySQL',flush=True)
create={'agentId':agent,'configurationRevision':saved['revision']}
session=request('POST','/v2/sessions',create,'session-'+attempt,201);report['session']=session
assert session==request('POST','/v2/sessions',create,'session-'+attempt,201)
print('Official Chat and runtime session linked',flush=True)
path='/v2/sessions/'+session['id']
message={'text':'查询订单 B 的状态，关联标识 '+marker}
accepted=request('POST',path+'/messages',message,'message-'+attempt,202);report['accepted']=accepted
assert accepted==request('POST',path+'/messages',message,'message-'+attempt,202)
print('One message dispatched; duplicate received the stored receipt',flush=True)
deadline=time.monotonic()+120;events=[];cursor='0'
while time.monotonic()<deadline:
    page=request('GET',path+'/events?after='+cursor);events.extend(page)
    if page:cursor=page[-1]['seq']
    if any(e['eventType'] in ('session.status_idle','session.error') for e in events):break
    time.sleep(3)
else:raise SystemExit('No terminal evidence within 120 seconds; not resubmitted')
report['events']=events
assert not any(e['eventType']=='session.error' for e in events),'Official runtime error'
assert any(e['eventType']=='agent.tool_result' and '已发货' in json.dumps(e,ensure_ascii=False) for e in events),'No successful tool result'
assert any(e['eventType']=='agent.message' and '已发货' in json.dumps(e,ensure_ascii=False) for e in events),'No final answer from tool result'
requests=[json.loads(line) for line in (STATE/'controlled-model-requests.jsonl').read_text().splitlines()]
requests=[item for item in requests if marker in json.dumps(item,ensure_ascii=False)]
reasoning=[item for item in requests if item.get('tools')]
assert len(reasoning)==2,'Expected two reasoning calls for one delivered message'
for item in reasoning:
    assert {t['function']['name'] for t in item['tools']}=={'orders__lookup_order'},'Unexpected tool exposed'
    for key in ('temperature','top_p','max_tokens'):assert item[key]==0,f'{key} zero was lost'
report['modelRequests']=requests
report['evidence']=request('GET',path+'/evidence')
report['result']='pass'
print(json.dumps({'result':'pass','sessionId':session['id'],'officialSessionId':session['officialSessionId'],'eventCount':len(events),'reasoningCalls':len(reasoning),'browserVerified':False},ensure_ascii=False))
