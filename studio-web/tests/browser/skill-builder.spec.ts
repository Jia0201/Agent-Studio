import {expect, test} from '@playwright/test';
import {createHash} from 'node:crypto';
import {readFile} from 'node:fs/promises';
import {modelId, runId, uiFixture} from './ui-fixtures';

test('智能创建在浏览器提取 PDF 与图片，校对后只生成预览', async ({page, baseURL}) => {
  test.setTimeout(120_000);
  await uiFixture(page);
  const list = {items:[], total:0, page:1, pageSize:12, limits:{maxFiles:128}};
  const actor = {userId:'user', workspaceId:'workspace', workspaceName:'页面验收空间',
    tenantId:'tenant', role:'admin', environment:'test', mockEnabled:false};
  const writes: string[] = [];
  const external: string[] = [];
  let materials: unknown;
  await page.route('**/*', async route => {
    const req = route.request();
    const url = new URL(req.url());
    if (url.origin !== new URL(baseURL!).origin) {
      external.push(url.origin);
      return route.abort();
    }
    if (url.pathname === '/api/studio/resource-entry') {
      return route.fulfill({json:{actor, skills:list, mcp:{items:[],total:0}}});
    }
    if (url.pathname === '/api/agent-builder/sessions') {
      return route.fulfill({json:{models:[{id:modelId,name:'测试模型',model:'chat'}],defaultDeploymentId:modelId}});
    }
    if (url.pathname.startsWith('/api/skill-workspaces')) {
      if (req.method() !== 'GET') writes.push(url.pathname);
      return route.fulfill({json:list});
    }
    if (url.pathname === '/api/skill-builder/generate') {
      materials = req.postDataJSON().materials;
      return route.fulfill({json:{
        requestKey:req.headers()['idempotency-key'], reply:'已整理订单检查步骤。',
        document:{name:'订单检查', description:'检查金额',
          files:[{path:'SKILL.md',contentBase64:Buffer.from('# 检查金额').toString('base64')}]},
      }});
    }
    return route.fallback();
  });

  await page.setViewportSize({width:660,height:120});
  await page.setContent('<body style="font:54px Arial;margin:0;padding:18px;background:white">ORDER TOTAL 123</body>');
  const png = await page.locator('body').screenshot();
  const pdf = await page.pdf();
  await page.setViewportSize({width:1440,height:900});
  await page.goto('/skills');
  await page.getByRole('button',{name:'智能创建'}).click();
  await expect(page).toHaveURL(/\/skills\/builder$/);
  const input = page.locator('input[type=file][aria-label="选择物料"]');
  await input.setInputFiles([
    {name:'order.pdf',buffer:pdf,mimeType:'application/pdf'},
    {name:'order.png',buffer:png,mimeType:'image/png'},
  ]);
  for (const name of ['order.pdf','order.png']) {
    await page.getByRole('button',{name:'查看物料 ' + name}).click({timeout:75_000});
    await expect(page.getByLabel('物料文字')).toHaveValue(/123/);
    await page.getByLabel('物料文字').fill('已校对 ' + name);
    await page.getByRole('button',{name:'确认修改'}).click();
  }
  await page.getByRole('button',{name:'一键创建 Skill'}).click();
  await expect(page.getByRole('button',{name:'确认保存草稿'})).toBeVisible();
  expect(materials).toEqual(['order.pdf','order.png'].map(name => ({name,content:'已校对 ' + name})));
  expect(writes).toEqual([]);
  expect(external).toEqual([]);
});

test('发送即进入对话，流式生成后反复调试预览，保存并独立发布后只带入发布版本评测', async ({page, baseURL}) => {
  test.setTimeout(120_000);
  await uiFixture(page);
  const id = '10000000-0000-4000-9000-000000000002';
  const policy = '10000000-0000-4000-9000-000000000003';
  const markdown = '# 订单金额检查\n\n读取订单的 total 字段，金额为负时拒绝该订单。\n\n## 输入示例\n\n```json\n{"total":12}\n```';
  const script = 'print("金额不能为负" if STUDIO_INPUT["total"] < 0 else "金额有效")';
  const file = (path:string, content:string) => ({path, contentBase64:Buffer.from(content).toString('base64')});
  const proposal = {name:'订单金额检查', description:'检查订单金额，拒绝负值。',
    files:[file('SKILL.md',markdown),file('main.py',script)]};
  const doc = proposal;
  const trial = {...doc,entrypoint:'main.py',policyVersionId:policy};
  const digest = 'a'.repeat(64), packageHash = 'b'.repeat(64);
  const draft = {...doc,id,status:'draft',draftRevision:'1',publishedRevision:'0',contentDigest:digest,
    canEdit:true,packageHash,capabilities:{scriptExecution:true}};
  const published = {...draft,status:'published',draftRevision:'2',publishedRevision:'1'};
  const generated = Buffer.from('用例 1：订单金额为负时应拒绝。');
  const attachment = {id:modelId, name:'验收用例.md', size:generated.length,
    sha256:createHash('sha256').update(generated).digest('hex')};
  const prompt = '创建一个含 Python 脚本的 Skill，检查订单金额是否为负，提供输入示例和验收用例。';

  // Hold each stream stage until the browser has rendered the preceding stage.
  await page.addInitScript(({doc, attachment, runId, markdown, script}) => {
    const fetch = window.fetch.bind(window);
    window.fetch = async (input, init) => {
      if (String(input) !== '/api/skill-builder/generate') return fetch(input,init);
      const headers = new Headers(init?.headers);
      if (headers.get('Accept') !== 'text/event-stream') return new Response(null,{status:406});
      const records = ['accepted','context','runtime','submitted','model','write_text','reply','sandbox_closed','validated']
        .map((step,i) => ({step,at:'2026-12-15T10:11:0'+i+'Z',
          ...(step === 'context' ? {materials:0,files:0} : {}),
          ...(step === 'runtime' ? {runner:'harness',environment:'execution'} : {})}));
      const text = '正在整理金额校验规则，';
      const rest = '已生成脚本和验收用例。';
      const stream = new ReadableStream({start(controller) {
        const push = (event:unknown) => controller.enqueue(new TextEncoder().encode('data: '+JSON.stringify(event)+'\r\n\r\n'));
        const split = markdown.indexOf('## 输入示例');
        window.addEventListener('fixture:accepted', () => {
          records.slice(0,2).forEach(record => push({type:'progress',record}));
        }, {once:true});
        window.addEventListener('fixture:progress', () => {
          records.slice(2,6).forEach(record => push({type:'progress',record}));
          push({type:'delta',text});
          for (const field of ['name','description'] as const) {
            push({type:'preview',patch:{field,value:doc[field]}});
          }
          push({type:'preview',patch:{path:'SKILL.md',text:markdown.slice(0,split),complete:false}});
        }, {once:true});
        window.addEventListener('fixture:files', () => {
          push({type:'preview',patch:{path:'SKILL.md',text:markdown.slice(split),complete:true}});
          push({type:'preview',patch:{path:'main.py',text:script,complete:true}});
        }, {once:true});
        window.addEventListener('fixture:finish', () => {
          push({type:'delta',text:rest});
          records.slice(6).forEach(record => push({type:'progress',record}));
          push({type:'done',result:{requestKey:headers.get('Idempotency-Key'),reply:text+rest,document:doc,records,
            runner:'harness',environment:'execution',tools:['studio_write_text'],runId,generatedFiles:[attachment]}});
          controller.close();
        }, {once:true});
      }});
      return new Response(stream,{headers:{'Content-Type':'text/event-stream'}});
    };
  },{doc:proposal, attachment, runId, markdown, script});

  const skills = '/api/skill-workspaces', preview = skills + '/sandbox-preview', detail = skills + '/' + id;
  const validation = {valid:true,issues:[],contentDigest:digest,packageHash,runtimeVerified:false};
  const writes: string[] = [], reads: string[] = [], external: string[] = [], operations: string[] = [];
  let released = false;
  await page.route('**/*', async route => {
    const req = route.request(), url = new URL(req.url()), path = url.pathname;
    const json = (value:unknown) => route.fulfill({json:value});
    if (url.origin !== new URL(baseURL!).origin) {
      external.push(url.origin);
      return route.abort();
    }
    if (path === '/api/agent-builder/sessions') {
      return json({models:[{id:modelId,name:'测试模型',model:'chat'}],defaultDeploymentId:modelId});
    }
    if (path === '/api/agent-sandbox/policies') {
      // 手动选择支持草稿试跑的环境。
      return json({status:'configured',items:[
        {id:'10000000-0000-4000-9000-000000000004',name:'仅发布运行',timeoutSeconds:20,draftExecution:false},
        {id:policy,name:'隔离环境',timeoutSeconds:20,draftExecution:true},
      ]});
    }
    if (path.startsWith('/api/agent-session-files/') && path.endsWith('/'+runId+'/'+attachment.id)) {
      return route.fulfill({body:generated,headers:{'Content-Disposition':'attachment'}});
    }
    if (!path.startsWith(skills) && !path.startsWith('/api/eval/')) return route.fallback();
    if (req.method() === 'GET') {
      reads.push(path);
      if (path === detail) return json(released ? published : draft);
      if (path === detail+'/versions/1' && released) return json({...published,version:'1',versionId:'v1',readOnly:true});
      if (path === skills && released) return json({items:[{...published,status:'modified',name:'未发布的修改'}],total:1});
      return json({items:[],total:0});
    }
    writes.push(path);
    const body = req.postDataJSON();
    if (path === preview+'/validate') {
      expect(body).toEqual({document:trial});
      return json(validation);
    }
    if (path === preview) {
      const key = req.headers()['idempotency-key'];
      operations.push(key);
      expect(body.document).toEqual(trial);
      return json({status:'succeeded',operationId:key,contentDigest:digest,packageHash,
        output:body.input.total < 0 ? '金额不能为负' : '金额有效'});
    }
    if (path === skills) {
      expect(body).toEqual(doc);
      return json(draft);
    }
    if (path === detail+'/validate') return json(validation);
    if (path === detail+'/publish') {
      expect(body).toEqual({expectedRevision:'1',contentDigest:digest});
      released = true;
      return json({...published,version:'1',versionId:'v1'});
    }
    return route.abort();
  });

  const button = (name:string) => page.getByRole('button',{name,exact:true});
  const desktop = {width:1920,height:1080}, narrow = {width:390,height:844};
  const candidate = page.getByLabel('生成中的 Skill',{exact:true});
  async function inspect(stage:'stream'|'preview'|'sandbox'|'evaluation') {
    const sizes = {desktop,narrow,...(stage === 'evaluation' ? {compact:{width:360,height:780}} : {})};
    for (const [view,size] of Object.entries(sizes)) {
      await page.setViewportSize(size);
      await expect.poll(()=>page.evaluate(()=>document.documentElement.scrollWidth)).toBeLessThanOrEqual(size.width);
      if (stage === 'sandbox') {
        const result = page.getByText('金额不能为负',{exact:true});
        await result.scrollIntoViewIfNeeded();
        await expect(result).toBeInViewport();
      }
      if (stage === 'evaluation') {
        const triggerInput = page.getByLabel('触发测试查询 1',{exact:true});
        await expect.poll(()=>triggerInput.evaluate(el=>el.clientWidth)).toBeGreaterThan(150);
        await expect(button('保存 Skills 评测集')).toBeInViewport();
      }
      if (process.env.SKILL_LIVE_SCREENSHOTS) {
        await page.screenshot({path:'output/skill-builder/live-'+stage+'-'+view+'.png',animations:'disabled'});
      }
      if (stage === 'stream' && view === 'narrow') {
        await button('预览与验证').click();
        await expect(candidate.locator('pre')).toBeInViewport();
        if (process.env.SKILL_LIVE_SCREENSHOTS) {
          await page.screenshot({path:'output/skill-builder/live-candidate-narrow.png',animations:'disabled'});
        }
        await button('对话').click();
      }
    }
    await page.setViewportSize(desktop);
  }
  await page.setViewportSize(desktop);
  await page.goto('/skills/builder');
  await page.getByLabel('Skill 需求').fill(prompt);
  await button('一键创建 Skill').click();
  const log = page.getByRole('log');
  await expect(log.getByText(prompt)).toBeVisible();
  await expect(log.getByText('正在提交需求…')).toBeVisible();
  await expect(button('一键创建 Skill')).toHaveCount(0);
  await expect(page.getByText('创建助手 · 测试模型',{exact:true})).toBeVisible();
  await expect(log.locator('.studio-brand-mark')).toBeVisible();
  await expect(log.getByText('已受理需求')).toHaveCount(0);
  await page.evaluate(()=>window.dispatchEvent(new Event('fixture:accepted')));
  await expect(log.getByText('收到，我会先核对需求和物料。')).toBeVisible();
  await expect(log.getByText('物料 0 份 · 文件 0 个')).toBeVisible();
  await expect(log.getByText('已调用模型')).toHaveCount(0);
  await page.evaluate(()=>window.dispatchEvent(new Event('fixture:progress')));
  await expect(log.getByText('已调用文本写入工具')).toBeVisible();
  await expect(log.getByText('正在整理金额校验规则，')).toBeVisible();
  await expect(button('确认保存草稿')).toHaveCount(0);
  await expect(candidate).toContainText(proposal.name);
  await expect(candidate.locator('pre')).toHaveText(markdown.split('## 输入示例')[0]);
  await expect(candidate.getByText('接收中',{exact:true})).toBeVisible();
  await expect(candidate.locator('input,textarea,[contenteditable=true]')).toHaveCount(0);
  await expect(page.getByRole('button',{name:/下载|沙箱验证|保存草稿/})).toHaveCount(0);
  await inspect('stream');
  await page.evaluate(()=>window.dispatchEvent(new Event('fixture:files')));
  const currentFile = candidate.getByRole('button',{name:'查看生成中的文件',exact:true});
  await expect(currentFile).toHaveText('main.py');
  await expect(candidate.locator('pre')).toHaveText(script);
  await currentFile.click();
  await page.getByRole('option',{name:'SKILL.md',exact:true}).click();
  await expect(candidate.locator('pre')).toHaveText(markdown);
  await button('跟随生成').click();
  await expect(currentFile).toHaveText('main.py');
  await expect(page.getByRole('button',{name:/下载|沙箱验证|保存草稿/})).toHaveCount(0);
  expect(writes).toEqual([]);
  await page.evaluate(()=>window.dispatchEvent(new Event('fixture:finish')));
  await expect(candidate).toHaveCount(0);
  await expect(log.locator('.ab-records')).toHaveJSProperty('open',false);
  await expect(log.getByLabel('本轮变更')).toContainText('名称 → '+proposal.name);
  await expect(log.getByLabel('本轮变更')).toContainText('入口 → main.py');
  await expect(log.getByLabel('本轮文件变更')).toContainText('SKILL.md');
  await expect(log.getByLabel('本轮文件变更')).toContainText('main.py');
  async function verifyDownload(action:string, name:string, expected:Buffer) {
    const [download] = await Promise.all([page.waitForEvent('download'),button(action).click()]);
    expect(download.suggestedFilename()).toBe(name);
    expect(await readFile(await download.path())).toEqual(expected);
  }
  await verifyDownload('下载生成文件 验收用例.md',attachment.name,generated);
  await expect(page.getByLabel('Skill 文件预览')).toContainText(markdown);
  await inspect('preview');
  await button('预览文件').click();
  await page.getByRole('option',{name:/main\.py$/}).click();
  await expect(page.getByLabel('Skill 文件预览')).toContainText(script);
  await verifyDownload('下载预览文件 main.py','main.py',Buffer.from(script));
  expect(writes).toEqual([]);

  await button('沙箱验证').click();
  await expect(button('在沙箱运行')).toBeDisabled();
  await button('试跑脚本').click();
  await page.getByRole('option',{name:'main.py'}).click();
  await expect(button('在沙箱运行')).toBeDisabled();
  await button('执行环境').click();
  await page.getByRole('option',{name:/隔离环境.*可调试草稿/}).click();
  await expect(button('在沙箱运行')).toBeEnabled();
  expect(writes).toEqual([]);
  await button('填入文档示例').click();
  await button('在沙箱运行').click();
  await expect(page.getByText('金额有效',{exact:true})).toBeVisible();
  await page.getByLabel('沙箱输入').fill('{"total":-1}');
  await expect(page.getByText('金额有效',{exact:true})).toHaveCount(0);
  await button('在沙箱运行').click();
  await expect(page.getByText('金额不能为负',{exact:true})).toBeVisible();
  expect(operations[0]).toBeTruthy();
  expect(operations[1]).toBeTruthy();
  expect(new Set(operations).size).toBe(2);
  const runs = [preview+'/validate',preview,preview];
  expect(writes).toEqual(runs);
  await inspect('sandbox');

  await button('确认保存草稿').click();
  await expect(button('发布新版本')).toBeEnabled();
  await expect(page.getByRole('button',{name:/功能评测/})).toHaveCount(0);
  await button('发布新版本').click();
  await expect(button('确认发布')).toBeVisible();
  expect(writes).toEqual([...runs,skills,detail+'/validate']);
  await button('确认发布').click();
  await expect(button('功能评测 · v1')).toBeEnabled();
  reads.length = 0;
  await button('功能评测 · v1').click();
  await expect(page).toHaveURL('/evaluations?mode=skills&skillId='+id+'&skillVersion=1&skillDigest='+digest);
  const dialog = page.getByRole('dialog');
  await expect(dialog).toContainText('已发布版本 订单金额检查 · v1');
  await expect(dialog.getByLabel('SKILL.md 正文')).toHaveValue(markdown);
  await expect(dialog.getByLabel('SKILL.md 正文')).not.toBeEditable();
  await expect(dialog.getByLabel('功能用例 1 输入')).toBeEditable();
  await expect(dialog.getByLabel('功能用例 1 预期结果')).toBeEditable();
  await inspect('evaluation');
  expect(reads).toContain(detail+'/versions/1');
  expect(reads).not.toContain(detail);
  expect(writes).toEqual([...runs,skills,detail+'/validate',detail+'/publish']);
  expect(external).toEqual([]);
});
