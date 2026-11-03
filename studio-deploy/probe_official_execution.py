#!/usr/bin/env python3
"""Phase-A integration probe, NOT acceptance of the platform/UI vertical path.
Uses the real official Service and SDK MCP gateway with controlled model/tool services.
"""
import json
import hashlib
import time
import uuid
import atexit
import datetime
import subprocess
import urllib.request
import urllib.error
from pathlib import Path

ROOT=Path(__file__).resolve().parents[1]
STATE=ROOT/'.local/v2-runtime'
identity=json.loads((STATE/'service-identity.json').read_text())
opener=urllib.request.build_opener(urllib.request.ProxyHandler({}))
evidence={'profile':'controlled-model-and-read-only-tool','officialVersion':'2.0.4','entry':'http://127.0.0.1:18104','requests':[]}
evidence['result']='incomplete'
evidence['startedAt']=datetime.datetime.now(datetime.timezone.utc).isoformat()
evidence['gitHead']=subprocess.check_output(['git','rev-parse','HEAD'],cwd=ROOT,text=True).strip()
evidence['probeSha256']=hashlib.sha256(Path(__file__).read_bytes()).hexdigest()
attempt=uuid.uuid4().hex
(STATE/'evidence').mkdir(exist_ok=True)
def persist():
    serialized=json.dumps(evidence,ensure_ascii=False,indent=2)
    (STATE/'evidence'/('official-'+attempt+'.json')).write_text(serialized)
    (STATE/'official-probe.json').write_text(serialized)
atexit.register(persist)
def request(port,method,path,body=None,token=None,expected=(200,201)):
    headers={'Content-Type':'application/json'}
    if token:headers['Authorization']='Bearer '+token
    req=urllib.request.Request(f'http://127.0.0.1:{port}'+path,method=method,headers=headers,data=None if body is None else json.dumps(body).encode())
    try:
        with opener.open(req,timeout=30) as response:status,raw=response.status,response.read()
    except urllib.error.HTTPError as error:status,raw=error.code,error.read()
    evidence['requests'].append({'method':method,'path':path,'port':port,'status':status})
    if status not in expected:
        error=json.loads(raw) if raw.startswith(b'{') else {}
        print(json.dumps({'failedPath':path,'status':status,'error':error.get('error','request failed')},ensure_ascii=False))
        raise SystemExit('Official integration probe failed; no automatic replay')
    return json.loads(raw) if raw else None

catalog=request(18105,'POST','/v1/discover',{'endpoint':'http://127.0.0.1:18106/mcp'},identity['mcpAdminToken'])
request(18105,'POST','/v1/bindings',{'endpoint':'http://127.0.0.1:18106/mcp','connectionId':'orders','revision':'1','catalogHash':catalog['hash'],'approvedReadOnlyTools':['lookup_order']},identity['mcpAdminToken'],(201,409))
token=request(18104,'POST','/api/auth/login',{'username':'studio-test-admin','password':identity['bootstrapPassword']})['token']
env=request(18104,'POST','/api/environments',{'name':'controlled-probe-'+uuid.uuid4().hex[:8],'type':'local','config':{}},token)
vault=request(18104,'POST','/api/vaults',{'displayName':'controlled MCP credential '+uuid.uuid4().hex[:8]},token)
request(18104,'POST','/api/vaults/'+vault['id']+'/credentials',{'type':'static_bearer','label':'controlled gateway consumption','target':'orders','secret':identity['mcpConsumerToken']},token)
pin={'baseUrl':'http://127.0.0.1:18107/v1','modelName':'controlled-model','credentialRef':'CONTROLLED_MODEL_KEY','parameters':{'temperature':0,'top_p':0,'max_tokens':0}}
serialized=json.dumps(pin,sort_keys=True,separators=(',',':')).encode();fingerprint=hashlib.sha256(serialized).hexdigest()
pinpath=STATE/'model-pins'/f'{fingerprint}.json'
if not pinpath.exists():pinpath.write_bytes(serialized)
definition={
    'name':'Controlled official Service probe','system':'请使用订单工具查询订单，基于工具结果回复。','model':'studio:'+fingerprint,'maxIters':4,
    'tools':[{'type':'agent_toolset','defaultConfig':{'enabled':False,'permissionPolicy':{'type':'deny'}}},{'type':'mcp_toolset','mcpServerName':'orders','defaultConfig':{'enabled':False,'permissionPolicy':{'type':'deny'}},'configs':[{'name':'lookup_order','enabled':True,'permissionPolicy':{'type':'always_allow'}}]}],
    'mcpServers':[{'name':'orders','type':'http','transport':'http','url':'http://127.0.0.1:18105/mcp/orders/1','enableTools':['lookup_order'],'required':True,'timeout':'PT10S'}],
    'skills':[],'defaultEnvironmentId':env['id'],'defaultVaultIds':[vault['id']]
}
# Official Harness protects coordination tools from the default allow filter.
# Explicit deny entries are required for this single-agent, read-only test profile.
platformTools='team listTasks listClaimableTasks createTask assignTask claimTask unclaimTask completeTask failTask sendMessage broadcastMessage listMessages listMembers spawnMember shutdownMember submitPlan approvePlan rejectPlan completeTeam agent_spawn agent_send agent_list agent_generate sessions_spawn sessions_send sessions_list sessions_history sessions_pending_completions task_output task_cancel task_list wait_async_results plan_enter plan_write plan_exit skill_manage propose_skill'.split()
definition['tools'][0]['configs']=[{'name':name,'enabled':False,'permissionPolicy':{'type':'deny'}} for name in platformTools]
agent=request(18104,'POST','/api/v1/agents',{'agentKey':'controlled-probe-'+uuid.uuid4().hex,'displayName':definition['name'],'ownerType':'user','binding':{'kind':'managed','priority':100},'definition':definition},token)['agent']
chat=request(18104,'POST','/api/v1/chats',{'tenant':agent['tenant'],'namespace':agent['namespace'],'agentId':agent['id'],'title':'Controlled execution probe'},token)['chat']
session={'id':chat['sessionId']}
evidence.update({'agentId':agent['id'],'chatId':chat['id'],'sessionId':session['id'],'runtimeSessionId':chat['runtimeSessionId'],'officialAgentVersion':1,'modelPin':fingerprint})
eventsPath='/api/v1/sessions/'+session['id']+'/events?after=0&limit=200'
marker='probe-'+uuid.uuid4().hex
modelOffset=len((STATE/'controlled-model-requests.jsonl').read_text().splitlines()) if (STATE/'controlled-model-requests.jsonl').exists() else 0
accepted=request(18104,'POST','/api/v1/chats/'+chat['id']+'/turns?tenant='+agent['tenant']+'&namespace='+agent['namespace'],{'message':'查询订单 B 的状态，关联标识 '+marker},token,(202,))
evidence['accepted']=accepted
deadline=time.monotonic()+90
while time.monotonic()<deadline:
    events=request(18104,'GET',eventsPath,token=token)['events']
    evidence['events']=events
    if any(item['eventType'] in ('session.status_idle','session.error') for item in events):break
    time.sleep(2)
else:raise SystemExit('No terminal evidence within 90s; not automatically resubmitting')
evidence['events']=events
(STATE/'official-probe.json').write_text(json.dumps(evidence,ensure_ascii=False,indent=2))
print(json.dumps({'sessionId':session['id'],'agentId':agent['id'],'eventTypes':[item['eventType'] for item in events]},ensure_ascii=False))
assert any(item['eventType']=='agent.message' for item in events),'No official final message'
assert any(item['eventType']=='agent.tool_use' for item in events),'No official tool use event'
assert not any(item['eventType']=='session.error' for item in events),'Official session has an error'
assert any(item['eventType'] in ('agent.tool_result','agent.mcp_tool_result') and '已发货' in json.dumps(item,ensure_ascii=False) for item in events),'No successful tool result evidence'
assert any(item['eventType']=='agent.message' and '已发货' in json.dumps(item,ensure_ascii=False) for item in events),'Final message does not contain the tool result'
modelRequests=[json.loads(line) for line in (STATE/'controlled-model-requests.jsonl').read_text().splitlines()[modelOffset:]]
modelRequests=[item for item in modelRequests if marker in json.dumps(item,ensure_ascii=False)]
reasoningRequests=[item for item in modelRequests if item.get('tools')]
assert len(reasoningRequests)==2,'Expected exactly two correlated reasoning requests'
for modelRequest in reasoningRequests:
    assert {tool['function']['name'] for tool in modelRequest.get('tools',[])}=={'orders__lookup_order'},'Unexpected tool exposed to model'
    for key in ('temperature','top_p','max_tokens'):assert modelRequest[key]==0,f'{key} zero did not reach actual model HTTP request'
evidence['correlatedModelRequests']=modelRequests
evidence['memoryMaintenanceRequests']=[item for item in modelRequests if not item.get('tools')]
print('Official Service + authorized SDK MCP + controlled model: passed; platform/UI path remains separate acceptance')
evidence['result']='pass'
