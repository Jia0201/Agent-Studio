#!/usr/bin/env node
// No browser, login, captcha, POST, model turn, tool call, DB initialization or service restart.
import {readFile,mkdir,writeFile} from 'node:fs/promises';
import {resolve,dirname} from 'node:path';
import {fileURLToPath} from 'node:url';
import {randomUUID,createHash} from 'node:crypto';
const root=resolve(dirname(fileURLToPath(import.meta.url)),'..');
const base=new URL(process.argv[2]??'http://127.0.0.1:18100');
if(base.origin!=='http://127.0.0.1:18100')throw new Error('This bounded probe only permits the local Java platform on port 18100');
const state=JSON.parse(await readFile(process.argv[3]??resolve(root,'.local/v2-runtime/requested-browser-state.json'),'utf8'));
const session=state.cookies?.find(c=>c.name==='studio_session'&&c.domain==='127.0.0.1'&&c.path==='/');
if(!session||/[\r\n;]/.test(session.value))throw new Error('Valid existing local test login required; this script never creates or renews login');
const report={startedAt:new Date().toISOString(),profile:'read-only-local-java-http',browserUsed:false,methods:['GET'],limitations:['Source and installed JAR may differ','Authentication last_seen or HTTP access logs may update normally','GET success does not validate mutation or official execution','No response bodies or credentials are persisted'],scriptSha256:createHash('sha256').update(await readFile(fileURLToPath(import.meta.url))).digest('hex'),requests:[]};
let halted=false;
async function get(path,label,expected=[200]){
 if(halted)return null;if(!path.startsWith('/')||path.includes('captcha')||path.includes('/exchange')||path.includes('/stream'))throw new Error('Read-only allowlist violation');
 const started=performance.now();let data=null;let status=0;let code=null;
 try{const response=await fetch(new URL(path,base),{method:'GET',headers:{Cookie:`studio_session=${session.value}`,'X-Studio-Request':'1'},redirect:'error',signal:AbortSignal.timeout(8000)});status=response.status;const type=response.headers.get('content-type')??'';const bytes=await response.arrayBuffer();if(bytes.byteLength>8*1024*1024)throw new Error('Response too large');if(type.includes('json')){data=JSON.parse(new TextDecoder().decode(bytes));const candidate=data?.error?.code??data?.code;if(typeof candidate==='string'&&/^[A-Z0-9_]{1,100}$/.test(candidate))code=candidate;} }
 catch(error){code=error?.name==='TimeoutError'?'HTTP_TIMEOUT':'HTTP_UNAVAILABLE';}
 const row={method:'GET',path,module:label,status,durationMs:Math.round(performance.now()-started),expected,pass:expected.includes(status),...(code?{code}:{} )};report.requests.push(row);console.log(JSON.stringify(row));if(status===401){halted=true;report.stopReason='Existing test login expired or revoked; no login was attempted';}return data;
}
const list=v=>Array.isArray(v)?v:Array.isArray(v?.items)?v.items:[];
const uuid=value=>typeof value==='string'&&/^[0-9a-f-]{36}$/i.test(value)?value:null;
const me=await get('/api/auth/me','identity');
if(!halted){
 for(const [path,label] of [['/healthz','process-health'],['/api/me','profile'],['/api/me/contexts','spaces'],['/api/providers','providers'],['/api/credentials','credentials'],['/api/provider-catalog','catalog'],['/api/agent-model-options','agent-models'],['/api/prompt-templates','prompts'],['/api/experiments','model-experiments'],['/api/usage','model-usage'],['/api/agent-api-keys','external-keys'],['/api/agent-api-keys/options','external-key-scope'],['/api/studio/gallery','agent-gallery'],['/api/studio/overview','observation'],['/api/agent-sandbox/policies','sandbox-policies']])await get(path,label);
 const deployments=await get('/api/deployments','models');const model=uuid(list(deployments)[0]?.id);if(model)await get(`/api/deployments/${model}/parameter-settings?operation=chat`,'model-parameters');
 const conversations=await get('/api/conversations','model-history');const conversation=uuid(list(conversations)[0]?.id);if(conversation)await get(`/api/conversations/${conversation}`,'model-history-detail');
 const agents=await get('/api/agent-applications','agent-applications');const agent=uuid(list(agents)[0]?.id);if(agent)for(const suffix of ['', '/versions','/releases','/test-suites','/runs'])await get(`/api/agent-applications/${agent}${suffix}`,'agent-detail'+suffix);
 const resources=await get('/api/agent-resources','agent-resources');const resource=uuid(list(resources)[0]?.id);if(resource)for(const suffix of ['', '/versions'])await get(`/api/agent-resources/${resource}${suffix}`,'resource-detail'+suffix);
 for(const kind of ['mobile_home','application_template','result_card']){const docs=await get(`/api/studio/design-documents?kind=${kind}`,'design-'+kind);const id=uuid(list(docs)[0]?.id);if(id){await get(`/api/studio/design-documents/${id}/versions`,'design-versions-'+kind);if(kind==='mobile_home'){await get(`/api/studio/mobile-homes/${id}/published`,'mobile-publication',[200,404]);await get(`/api/studio/mobile-homes/${id}/sessions`,'mobile-sessions',[200,404]);}}}
 await get('/api/me/avatar','private-avatar',[200,404]);
 const tenant=uuid(me?.tenantId),space=uuid(me?.workspaceId);if(tenant){await get(`/api/tenants/${tenant}/workspaces`,'tenant-spaces');await get(`/api/tenants/${tenant}/members`,'tenant-permission',[200,403]);if(space)for(const suffix of ['members','candidates'])await get(`/api/tenants/${tenant}/workspaces/${space}/${suffix}`,'space-permission',[200,403]);}
}
report.completedAt=new Date().toISOString();report.total=report.requests.length;report.passed=report.requests.filter(r=>r.pass).length;report.failed=report.total-report.passed;report.result=halted?'blocked':report.failed?'gaps-observed':'read-only-get-pass';
const directory=resolve(root,'studio-deploy/evidence');await mkdir(directory,{recursive:true});const output=resolve(directory,`http-readonly-${new Date().toISOString().replace(/[:.]/g,'-')}-${randomUUID()}.json`);await writeFile(output,JSON.stringify(report,null,2)+'\n',{flag:'wx'});console.log(JSON.stringify({result:report.result,total:report.total,passed:report.passed,failed:report.failed,evidence:output}));process.exitCode=report.failed||halted?1:0;
