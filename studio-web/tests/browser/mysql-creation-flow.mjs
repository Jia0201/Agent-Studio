// Isolated Java + MySQL acceptance. One foreground run, no retries. Builder mode uses a controlled model behind the official runtime.
import { chromium } from '@playwright/test';
import { createServer, request } from 'node:http';
import { readFile, access, mkdir, lstat, realpath, writeFile } from 'node:fs/promises';
import { dirname, resolve, sep, extname } from 'node:path';
import { fileURLToPath } from 'node:url';
import { once } from 'node:events';

const web = resolve(dirname(fileURLToPath(import.meta.url)), '../..');
const out = resolve(web, 'output/create-review');
const root = resolve(web, process.env.STUDIO_FLOW_DIST || 'dist');
if (root !== resolve(web, 'dist') && !root.startsWith(out+sep)) throw Error('Expected an isolated workbench build');
await mkdir(out, {recursive:true});
const target = process.env.STUDIO_FLOW_API;
const phone = process.env.STUDIO_FLOW_PHONE;
const password = process.env.STUDIO_FLOW_PASSWORD;
const mode = process.env.STUDIO_FLOW_MODE || 'both';
const resume = process.env.STUDIO_FLOW_APP;
const homeId = process.env.STUDIO_FLOW_SESSION;
for (const key of ['STUDIO_FLOW_PHONE','STUDIO_FLOW_PASSWORD']) delete process.env[key];
if(!/^http:\/\/127\.0\.0\.1:\d{2,5}$/.test(target) || !phone || !password || !['home','playground','both','approval','builder'].includes(mode)) {
  throw new Error('Missing synthetic login / isolated loopback API / mode');
}
const api = new URL(target);
await access(resolve(root,'index.html'));
const server = createServer(async (req, res) => {
  if(req.headers.host !== '127.0.0.1:' + server.address().port ||
    (req.headers.origin && req.headers.origin !== 'http://' + req.headers.host)) {
    res.writeHead(403).end(); return;
  }
  if(req.url.startsWith('/api/')) {
    const upstream = request({
      host:api.hostname,port:api.port,method:req.method,path:req.url,
      headers:{...req.headers,host:api.host,origin:'http://127.0.0.1:5180','x-studio-request':'1'},
    }, response=>{
      res.writeHead(response.statusCode, response.headers);
      response.pipe(res);
    });
    upstream.once('error',()=>res.writeHead(502).end());
    req.pipe(upstream);
    return;
  }
  if(req.method!=='GET' || req.url.startsWith('/agent-runtime/')) {res.writeHead(404).end();return;}
  try {
    const path = new URL(req.url,'http://127.0.0.1').pathname;
    const file = path.startsWith('/assets/') ? resolve(root,'.'+path) : resolve(root,'index.html');
    if(!file.startsWith(root+sep))throw Error();
    const data = await readFile(file);
    res.writeHead(200,{'content-type':({'.html':'text/html; charset=utf-8','.js':'application/javascript','.css':'text/css','.svg':'image/svg+xml','.woff2':'font/woff2'})[extname(file)] || 'application/octet-stream'}).end(data);
  } catch {res.writeHead(404).end();}
});
server.listen(0,'127.0.0.1');
await once(server,'listening');
const addr='http://127.0.0.1:'+server.address().port;
const clean = value=>typeof value==='string' && /^[a-zA-Z0-9_-]{1,80}$/.test(value)?value:'unknown';
let browser, status, step='launch';
function check(ok,label) {if(!ok){step=label;throw Error('assertion');}}
async function data(response,label) {
  const result = await response.json().catch(()=>({}));
  if(!response.ok()) {
    step=label;
    status=response.status();
    throw Error('http');
  }
  return result;
}
async function flow() {
  const executablePath = process.env.STUDIO_BROWSER_EXECUTABLE || undefined;
  browser=await chromium.launch({headless:true,executablePath,args:['--no-proxy-server']});
  const context=await browser.newContext({viewport:{width:1440,height:900},deviceScaleFactor:1,locale:'zh-CN',baseURL:addr});
  context.setDefaultTimeout(45000);
  step='login';
  const get=async path=>data(await context.request.get('/api'+path,{timeout:45000,maxRedirects:0}),'GET');
  const captcha=await get('/auth/captcha');
  await data(await context.request.post('/api/auth/login/password',{data:{phone,password,captcha:'T3ST',challengeId:captcha.challengeId},timeout:45000,maxRedirects:0}),'login');
  await get('/auth/me');
  console.log('login ok');
  const page=await context.newPage();
  const missing=new Set();
  page.on('response',response=>{
    const path=new URL(response.url()).pathname;
    if(!path.startsWith('/api/') || response.status()<400)return;
    status=response.status();
    if(status>=500) missing.add(status+' '+path.replace(/[0-9a-f-]{32,}/g,'{id}'));
  });
  const button = name=>page.getByRole('button',{name,exact:true});
  async function team() {
    await page.getByText('计划执行',{exact:true}).click();
    await page.getByText('AI Teams',{exact:true}).click();
    await button('添加成员').click();
    await page.getByLabel('成员 1 名称').fill('审核员');
    await page.getByLabel('成员 1 职责').fill('核对清单');
    await page.getByRole('switch',{name:'共享任务进度'}).check();
    await page.getByRole('spinbutton',{name:'最大计划步骤'}).fill('23');
  }
  async function write(name,path,method='POST'){
    const wait=page.waitForResponse(r=>new URL(r.url()).pathname==='/api'+path && r.request().method()===method,{timeout:90000});
    await button(name).click();
    return data(await wait,step);
  }
  async function shot(name) {
    await page.locator('.exe-settings').evaluate(el=>el.scrollIntoView({block:'start'}));
    await page.screenshot({path:resolve(out,name+'.png'),animations:'disabled'});
  }
  const checkDefinition=(detail,count)=>{
    const d=detail?.draft?.definition;
    check(d?.execution?.mode==='plan' && d.execution.collaboration==='teams' && d.execution.steps===count && d.members?.length===2 &&
      d.members[1].name==='审核员' && d.members[1].systemPrompt==='核对清单' && d.members[0].allowTargets?.includes(d.members[1].key),step+'-definition');
    console.log('verified',step,'revision',Number(detail.draft.revision),'steps',count);
  };
  if(mode==='builder'){
    step='builder-output';
    const uuid=/^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/i;
    const file=resolve(web,process.env.STUDIO_FLOW_BUILDER_RESULT || '');
    check(dirname(file)===out && await realpath(out)===out &&
      /^[A-Za-z0-9][A-Za-z0-9._-]{0,120}$/.test(file.slice(out.length+1)),'builder-result-outside-review');
    check(await lstat(file).then(()=>false,err=>err.code==='ENOENT'),'builder-result-already-exists');
    const mask=[page.getByText(phone),page.locator('input[type="password"],.captcha')];
    const shotBuilder=label=>page.screenshot({path:resolve(out,'mysql-builder-'+label+'-1440.png'),animations:'disabled',mask});
    const command=async (label,action,sid)=>{
      const [response]=await Promise.all([
        page.waitForResponse(r=>{
          const path=new URL(r.url()).pathname;
          return path.startsWith('/api/agent-builder/sessions/') && r.request().method()==='POST' &&
            r.request().postDataJSON()?.action===action;
        },{timeout:125000}),
        button(label).click(),
      ]);
      const result=await data(response,step);
      const submitted=response.request().postDataJSON();
      check(uuid.test(result.id) && (!sid || result.id===sid) &&
        new URL(response.url()).pathname==='/api/agent-builder/sessions/'+result.id &&
        result.revision===submitted.revision+1,'builder-command-scope');
      return {result,submitted};
    };
    step='builder-model';
    const index=await get('/agent-builder/sessions');
    check(index.models?.length===1 && index.models[0].id,'builder-single-controlled-model');
    const model=index.models[0];
    await page.goto('/home');
    const picker=button('创建助手模型');
    await picker.click();
    await page.getByRole('option',{name:'助手 · '+model.name+' · '+model.model,exact:true}).click();
    check((await picker.textContent()).includes(model.name),'builder-model-not-selected');
    await page.getByRole('button',{name:/^草稿修改方式，/}).click();
    await page.locator('.ab-mode-list').getByRole('button',{name:/逐步确认/}).click();
    await button('草稿修改方式，逐步确认').waitFor();
    const input='创建计划团队';
    await page.getByLabel('描述 Agent 创建需求',{exact:true}).fill(input);
    step='builder-proposal';
    const {result:proposed,submitted}=await command('创建 Agent','start');
    check(submitted.input===input && submitted.mode==='step' && submitted.builderDeploymentId===model.id &&
      proposed.mode==='step' && proposed.builderDeploymentId===model.id && !proposed.application,'builder-start');
    const plan=proposed.pending?.execution;
    check(proposed.turns?.some(t=>t.input===input && t.reply?.trim()) && plan?.mode==='plan' &&
      plan.collaboration==='teams' && plan.shareProgress===true && plan.members?.length>0,'builder-invalid-proposal');
    await page.getByText('查看待应用的执行设置',{exact:true}).click();
    await page.getByText('计划执行 · AI Teams',{exact:true}).waitFor();
    await button('确认修改').scrollIntoViewIfNeeded();
    await shotBuilder('proposal');
    step='builder-approve';
    const sid=proposed.id;
    const {result:approved}=await command('确认修改','approve',sid);
    check(!approved.pending && !approved.application && approved.draft?.execution?.shareProgress===true,'builder-change-not-applied');
    const shared=page.getByRole('switch',{name:'共享任务进度',exact:true});
    await shared.waitFor();
    check(await shared.isChecked(),'builder-shared-progress-not-selected');
    if(!approved.draft.deploymentId){
      await button('首页 Agent 模型连接').click();
      await page.getByRole('option',{name:model.name+' · '+model.model,exact:true}).click();
    }
    step='builder-save';
    const {result:saved}=await command('保存 Agent','save',sid);
    const app=saved.application?.application?.id;
    check(uuid.test(app),'builder-invalid-application-id');
    await button('打开操场').waitFor();
    step='builder-restored';
    await page.reload();
    await button('打开操场').waitFor();
    check(await button('保存 Agent').isDisabled() && await shared.isChecked(),'builder-not-restored');
    const restored=await get('/agent-builder/sessions/'+sid);
    const detail=await get('/agent-applications/'+app);
    const d=detail.draft?.definition;
    check(restored.application?.application?.id===app && restored.saved?.execution?.shareProgress===true &&
      restored.draft.execution?.shareProgress===true && detail.application?.id===app &&
      d?.execution?.mode==='plan' && d.execution.collaboration==='teams' && d.execution.shareProgress===true &&
      d.members?.length===plan.members.length+1,'builder-application-not-restored');
    for (const [i,member] of plan.members.entries()){
      const stored=d.members.find(m=>m.key==='member_'+member.id);
      check(stored?.name===member.name && stored.systemPrompt===member.role &&
        (await page.getByLabel('成员 '+(i+1)+' 名称',{exact:true}).inputValue())===member.name,'builder-member-not-restored');
    }
    await shared.scrollIntoViewIfNeeded();
    await shotBuilder('saved');
    check(missing.size===0,'unexpected-platform-errors');
    let resultText=app;
    if(process.env.STUDIO_FLOW_BUILDER_SEND==='1'){
      step='builder-open-debug';
      await page.goto('/agents/debug?application='+app);
      const prompt='受控审批演练';
      await page.getByRole('textbox',{name:'给 Agent 发送消息',exact:true}).fill(prompt);
      const isSubmission=req=>req.method()==='POST' && req.url()===addr+'/api/agent-runs';
      let posts=0;
      page.on('request',req=>{if(isSubmission(req)) posts++;});
      step='builder-send';
      const [response]=await Promise.all([
        page.waitForResponse(r=>isSubmission(r.request()),{timeout:125000}),
        button('发送消息').click(),
      ]);
      const sent=await data(response,step);
      const request=response.request();
      const sessionId=sent.sessionId;
      const inputEventSeq=sent.receipt?.inputEventSeq;
      check(posts===1 && response.status()===202 && sent.accepted===true &&
        request.postDataJSON()?.input===prompt && uuid.test(sessionId) &&
        typeof inputEventSeq==='string' && /^[1-9]\d{0,18}$/.test(inputEventSeq) &&
        sent.receipt?.studio?.requestKey===request.headers()['idempotency-key'],'builder-receipt');
      resultText=JSON.stringify({applicationId:app,sessionId,inputEventSeq});
      console.log('verified single debug request accepted 202');
    }
    await writeFile(file,resultText,{encoding:'utf8',flag:'wx',mode:0o600});
    console.log('verified proposal, approval, saved application and shared progress');
    return;
  }
  if(mode==='approval'){
    const decision=process.env.STUDIO_FLOW_DECISION ?? 'approve';
    check(['approve','reject'].includes(decision),'invalid-decision');
    const prefix=decision==='reject'?'mysql-rejection':'mysql-approval';
    step='approval-scope';
    const app=clean(resume),runId=clean(process.env.STUDIO_FLOW_RUN),sessionId=clean(process.env.STUDIO_FLOW_RUN_SESSION);
    check(![app,runId,sessionId].includes('unknown'),'invalid-approval-scope');
    const path='/agent-runs/'+runId+'?sessionId='+sessionId;
    const {run}=await get(path);
    check(run?.id===runId && run.sessionId===sessionId && run.status==='waiting_tool_confirmation','approval-not-waiting');
    const active=run.toolConfirmations?.filter(t=>t.canDecide===true && Date.parse(t.expiresAt)>Date.now());
    check(active?.length===1 && clean(active[0].id)!=='unknown','expected-single-active-confirmation');
    const ticket=active[0];
    const confirmPath='/api/agent-runs/'+runId+'/tool-confirmations/'+ticket.id;
    let submitted=0;
    page.on('request', request=>{
      if(request.method()==='POST' && new URL(request.url()).pathname.includes('/tool-confirmations/')) submitted++;
    });
    step='approval-page';
    await page.goto('/agents/debug?application='+app+'&session='+sessionId+'&run='+runId);
    const pane=page.locator('.as-conversation[data-run-id="'+runId+'"][data-session-id="'+sessionId+'"]');
    const item=pane.getByRole('article',{name:ticket.toolName,exact:true}).filter({hasText:ticket.id});
    const submit=item.getByRole('button',{name:decision==='reject'?'拒绝':'同意本次调用',exact:true});
    await submit.waitFor({state:'visible'});
    if(ticket.targetMemberName) await item.getByText('委派给 '+ticket.targetMemberName).waitFor();
    const eventRow=page.locator('.as-debug-summary .as-execution-facts > div').filter({hasText:'持久事件'});
    await eventRow.getByText(/^[1-9]\d*$/).waitFor({state:'visible'});
    const screenshot=name=>page.screenshot({path:resolve(out,name+'.png'),animations:'disabled',mask:[page.getByText(phone)]});
    await screenshot(prefix+'-before-1440');
    step='approval-submit';
    const [response]=await Promise.all([
      page.waitForResponse(r=>{
        const u=new URL(r.url());
        return r.request().method()==='POST' && u.pathname===confirmPath && u.searchParams.get('sessionId')===sessionId;
      },{timeout:90000}),
      submit.click(),
    ]);
    check(response.request().postDataJSON()?.decision===decision,'wrong-approval-decision');
    const receipt=await data(response,step);
    check(response.status()===202 && receipt?.accepted===true && receipt.confirmationId===ticket.id,'approval-receipt');
    console.log(decision,'accepted 202');
    step='approval-completion';
    await pane.locator('.as-conversation__toolbar .as-status[data-terminal="true"]').waitFor({state:'visible',timeout:120000});
    check(await pane.locator('.as-conversation__toolbar .as-status--success').count()===1,'approval-run-not-successful');
    await pane.getByRole('region',{name:'工具调用确认'}).waitFor({state:'hidden'});
    const {run:done}=await get(path);
    check(done?.id===runId && done.sessionId===sessionId && done.status==='succeeded','approval-completion-not-confirmed');
    step='approval-evidence';
    const events=await get('/agent-runs/'+runId+'/events?after=0&sessionId='+sessionId);
    check(events.run?.status==='succeeded' && events.run.id===runId && events.run.sessionId===sessionId,'wrong-terminal-events');
    const count=new Set(events.items.filter(e=>e.runId===runId && e.eventSequence).map(e=>e.eventSequence)).size;
    check(count>0 && events.items.some(e=>e.runId===runId && e.eventType==='tool.operation.succeeded' &&
      e.payload.studioProgress?.visible===true && e.payload.studioProgress.completed===1 && e.payload.studioProgress.total===1),'missing-final-plan-event');
    await pane.getByText('已完成 1 / 1 步',{exact:true}).waitFor({state:'visible',timeout:45000});
    await eventRow.getByText(String(count),{exact:true}).waitFor({state:'visible',timeout:45000});
    check(submitted===1,'unexpected-approval-post-count');
    console.log('terminal events',count,'progress 1/1');
    await screenshot(prefix+'-success-1440');
    check(missing.size===0,'unexpected-platform-errors');
    return;
  }
  if(mode!=='playground'){
    step='home-session';
    const index=await get('/agent-builder/sessions');
    const found=index.items.filter(item=>homeId?item.id===homeId:item.name==='对话创建');
    check(found.length===1,'matching-home-session-count');
    const sid=clean(found[0].id);
    const path='/agent-builder/sessions/'+sid;
    const before=await get(path);
    check(!before.pending && !before.application && !before.draft.execution?.members?.length,'builder-session-not-fresh');
    await page.goto('/home?builder='+sid);
    step='home-form';
    await page.getByLabel('Agent 名称',{exact:true}).fill('对话创建 · 计划审核组');
    if(!before.draft.deploymentId) {
      await button('首页 Agent 模型连接').click();
      await page.getByRole('option',{name:/受控模型/}).click();
    }
    await team();
    step='home-save';
    await write('保存 Agent',path);
    await button('打开操场').waitFor({state:'visible'});
    step='home-reload';
    await page.reload();
    await page.getByLabel('成员 1 名称').waitFor();
    check(await page.getByLabel('成员 1 名称').inputValue()==='审核员' && await button('保存 Agent').isDisabled(),'builder-not-restored');
    const restored=await get(path);
    checkDefinition(await get('/agent-applications/'+clean(restored.application.application.id)),23);
    await shot('mysql-home-1440');
  }
  if(mode!=='home'){
    let app=resume ? clean(resume) : undefined;
    if(!app){
      step='playground-form';
      await page.goto('/agents/new');
      await page.getByRole('textbox',{name:/^名称/}).fill('操场创建 · 计划审核组');
      await button('Agent 模型').click();
      await page.getByRole('option',{name:/受控模型/}).click();
      await page.locator('#agent-instructions').fill('核对审核清单，按计划完成。');
      await team();
      await shot('mysql-create-1440');
      step='playground-create';
      const detail=await write('创建智能体','/agent-applications');
      app=clean(detail.application.id);
      checkDefinition(detail,23);
      await page.waitForURL(/agents\/overview/);
    }
    step='playground-read';
    const path='/agent-applications/'+app;
    const existing=await get(path);
    checkDefinition(existing,23);
    await page.goto('/agents/members?application='+app);
    const execution=page.locator('summary').filter({hasText:'应用执行设置'});
    await execution.click();
    const steps=page.getByRole('spinbutton',{name:'最大计划步骤'});
    check(await steps.inputValue()==='23','playground-read-steps');
    await steps.fill('27');
    step='playground-patch';
    const detail=await write('保存',path+'/draft','PATCH');
    checkDefinition(detail,27);
    check(detail.draft.revision>existing.draft.revision,'revision-not-advanced');
    step='playground-reload';
    await page.reload();
    await execution.click();
    check(await steps.inputValue()==='27','playground-new-steps');
    checkDefinition(await get(path),27);
    await shot('mysql-edit-1440');
  }
  check(missing.size===0,'unexpected-platform-errors '+[...missing].join(', '));
}
try {
  await flow();
  console.log('PASS',mode);
} catch(error) {
  console.error('FAIL at',step,status ?? 'no-http-error');
  process.exitCode=1;
} finally {
  await browser?.close();
  server.closeAllConnections();
  server.close();
}
