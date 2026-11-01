import { randomUUID } from 'node:crypto';
import sharp from 'sharp';
import { testPhone, testPassword } from '../../scripts/cli';
import { test, expect, env } from './fixtures';

test('[PROMPT-UI-01] 真实模板新建、搜索、变量、版本与软删除',async({page,playwright,authState},info)=>{
  const cleanup=await playwright.request.newContext({baseURL:env.WEB_ORIGIN,storageState:authState,extraHTTPHeaders:{origin:env.WEB_ORIGIN,'x-studio-request':'1'}});
  const name=`模板验收-${randomUUID().slice(0,8)}`;let id='';
  try {
    await page.goto('/#/prompts');await page.getByRole('button',{name:'新建提示词',exact:true}).first().click();
    const editor=page.getByRole('dialog');await editor.getByLabel('提示词名称',{exact:true}).fill(name);await editor.getByLabel('描述',{exact:true}).fill('紧凑提示词卡片验收');
    await editor.getByRole('button',{name:'提示词内容',exact:true}).click();await editor.getByLabel('提示词内容',{exact:true}).fill('请用 {{language}} 回答：{{content}}');
    await editor.getByRole('button',{name:'变量',exact:true}).click();await expect(editor.locator('.prompt-variable-definition')).toHaveCount(2);
    const creation=page.waitForResponse(response=>response.url().endsWith('/api/prompt-templates')&&response.request().method()==='POST');await editor.getByRole('button',{name:'保存',exact:true}).click();const response=await creation;expect(response.status()).toBe(200);id=(await response.json()).id;
    await expect(page.getByRole('dialog')).toHaveCount(0);await page.getByLabel('搜索提示词',{exact:true}).fill(name);await expect(page.locator('.prompt-card')).toHaveCount(1);
    await page.screenshot({path:info.outputPath('提示词模板卡片.png'),fullPage:true});
    await page.getByRole('button',{name:`${name}的更多操作`}).click();await page.getByRole('button',{name:'编辑',exact:true}).click();const editing=page.getByRole('dialog',{name:'编辑提示词',exact:true});await expect(editing).toBeVisible();await editing.getByRole('textbox',{name:'描述',exact:true}).fill('更新后的提示词说明');await page.getByRole('dialog').getByRole('button',{name:'保存',exact:true}).click();await expect(page.getByRole('dialog')).toHaveCount(0);
    await page.locator('.prompt-card-main').click();await page.getByRole('dialog').getByRole('button',{name:'版本记录',exact:true}).click();await expect(page.getByRole('button',{name:/版本 1 ·/})).toBeVisible();await expect(page.getByRole('button',{name:/版本 2 ·/})).toBeVisible();await page.getByRole('dialog').getByRole('button',{name:'关闭',exact:true}).click();
    await page.getByRole('button',{name:`${name}的更多操作`}).click();await page.getByRole('button',{name:'删除',exact:true}).click();await expect(page.getByRole('dialog')).toContainText('删除不会影响历史运行记录');await page.getByRole('button',{name:'确认删除',exact:true}).click();await expect(page.locator('.prompt-card')).toHaveCount(0);
    const versions=await page.request.get(`/api/prompt-templates/${id}/versions`);expect(versions.status()).toBe(200);expect((await versions.json()).items.length).toBe(2);
  } finally {try{if(id)await cleanup.delete(`/api/prompt-templates/${id}`);}finally{await cleanup.dispose();}}
});

test('[PROMPT-UI-02] 已有草稿不能被模板静默覆盖，变量必填，取消保存二次确认',async({page})=>{
  const name=`插入验收-${randomUUID().slice(0,8)}`;
  const response=await page.request.post('/api/prompt-templates',{headers:{origin:env.WEB_ORIGIN,'x-studio-request':'1'},data:{name,content:'你好 {{person}}',category:'验收',supportedOperations:['chat'],variables:[]}});expect(response.status()).toBe(200);const {id}=await response.json();
  try {await page.goto('/');await page.getByTestId('chat-input').fill('现有草稿');await page.getByRole('button',{name:'选择提示词',exact:true}).click();const picker=page.getByRole('dialog',{name:'选择提示词'});await picker.getByLabel('搜索提示词').fill(name);await picker.locator('.prompt-picker-item').click();await expect(picker.getByRole('button',{name:'确认插入',exact:true})).toBeDisabled();await picker.getByLabel('person',{exact:true}).fill('世界');await expect(page.getByTestId('chat-input')).toHaveValue('现有草稿');await picker.getByRole('button',{name:'插入到光标位置',exact:true}).click();await picker.getByRole('button',{name:'确认插入',exact:true}).click();await expect(page.getByTestId('chat-input')).toHaveValue('现有草稿你好 世界');await expect(page.getByTestId('chat-input')).toBeFocused();
    await page.goto('/#/prompts');await page.getByRole('button',{name:'新建提示词',exact:true}).first().click();await page.getByLabel('提示词名称',{exact:true}).fill('尚未保存');await page.keyboard.press('Escape');await expect(page.getByRole('dialog',{name:'放弃未保存的修改？'})).toBeVisible();await page.getByRole('button',{name:'继续编辑',exact:true}).click();await expect(page.getByLabel('提示词名称',{exact:true})).toHaveValue('尚未保存');await page.getByRole('button',{name:'取消',exact:true}).click();await page.getByRole('button',{name:'放弃修改',exact:true}).click();await expect(page.getByRole('dialog')).toHaveCount(0);
  } finally {await page.request.delete(`/api/prompt-templates/${id}`,{headers:{origin:env.WEB_ORIGIN,'x-studio-request':'1'}});}
});

test('[ACCOUNT-UI-01] 用户菜单、设置焦点锁、密码字段与响应式',async({page},info)=>{
  await page.goto('/');
  for(const [width,height] of [[1440,900],[1280,800],[1024,768],[390,844]]) {
    await page.setViewportSize({width,height});await page.getByRole('button',{name:'用户菜单',exact:true}).click();await expect(page.getByRole('button',{name:'个人设置',exact:true})).toBeVisible();await page.getByRole('button',{name:'个人设置',exact:true}).click();const dialog=page.getByRole('dialog',{name:'个人设置'});await expect(dialog.getByText(/手机号/)).toBeVisible();await expect(dialog.locator('input[aria-label="手机号"]')).toHaveCount(0);const box=(await dialog.boundingBox())!;expect(box.x).toBeGreaterThanOrEqual(0);expect(box.y).toBeGreaterThanOrEqual(0);expect(box.x+box.width).toBeLessThanOrEqual(width+1);expect(box.y+box.height).toBeLessThanOrEqual(height+1);
    await page.keyboard.press('Tab');expect(await page.evaluate(()=>Boolean(document.activeElement?.closest('[role="dialog"]')))).toBe(true);await dialog.getByRole('button',{name:'账号安全',exact:true}).click();await expect(dialog.getByLabel('当前密码',{exact:true})).toHaveAttribute('autocomplete','current-password');await expect(dialog.getByLabel('新密码',{exact:true})).toHaveAttribute('autocomplete','new-password');await expect(dialog.getByRole('button',{name:'保存密码'})).toBeDisabled();await page.screenshot({path:info.outputPath(`用户设置-${width}.png`)});await page.keyboard.press('Escape');await expect(page.getByRole('dialog')).toHaveCount(0);await expect(page.getByRole('button',{name:'用户菜单',exact:true}).last()).toBeFocused();
  }
});

test('[VECTOR-UI-01][COMPOSER-UI-01] 向量入口关闭，紧凑输入框尺寸',async({page})=>{
  await page.goto('/#/vector');await expect(page.getByTestId('chat-input')).toBeVisible();await expect(page.getByRole('button',{name:'向量',exact:true})).toHaveCount(0);await page.setViewportSize({width:1440,height:900});const shell=page.locator('.floating-composer');const box=(await shell.boundingBox())!;expect(box.width).toBeLessThanOrEqual(831);expect(box.height).toBeLessThanOrEqual(60);const textarea=page.getByTestId('chat-input');await textarea.fill('单行输入');const input=(await textarea.boundingBox())!;expect(Math.abs(input.y+input.height/2-box.y-box.height/2)).toBeLessThanOrEqual(2);await textarea.fill(Array.from({length:20},()=> '多行文字').join('\n'));expect(await textarea.evaluate(node=>node.clientHeight)).toBeLessThanOrEqual(145);expect(await textarea.evaluate(node=>node.scrollHeight>node.clientHeight)).toBe(true);await page.setViewportSize({width:390,height:844});expect(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1)).toBe(true);
});

test('[ACCOUNT-UI-02] 独立账号真实修改资料、头像、密码与退出返回隔离',async({browser,playwright,authState},info)=>{
  // 账号和密码操作使用不录制 Trace 的独立 context，避免请求体或输入快照留存密码。
  const headers={origin:env.WEB_ORIGIN,'x-studio-request':'1'};
  const admin=await playwright.request.newContext({baseURL:env.WEB_ORIGIN,storageState:authState,extraHTTPHeaders:headers});
  const phone=testPhone(),password=testPassword(),nextPassword=testPassword();
  const account=await admin.post('/api/admin/members',{data:{phone,password,role:'member'}});expect(account.status()).toBe(200);await admin.dispose();
  const login=await playwright.request.newContext({baseURL:env.WEB_ORIGIN,extraHTTPHeaders:headers});
  const challenge=await(await login.get('/api/auth/captcha')).json();expect((await login.post('/api/auth/login/password',{data:{phone,password,challengeId:challenge.challengeId,captcha:'T3ST'}})).status()).toBe(200);
  const context=await browser.newContext({baseURL:env.WEB_ORIGIN,storageState:await login.storageState(),viewport:{width:1280,height:800}});await login.dispose();
  const page=await context.newPage();let avatarId='';
  try {
    await page.goto('/#chat');await page.getByRole('link',{name:'历史记录',exact:true}).click();await page.getByRole('button',{name:'模型实验',exact:true}).click();await page.getByRole('link',{name:'语言模型',exact:true}).click();await page.getByRole('button',{name:'用户菜单',exact:true}).click();await page.getByRole('button',{name:'个人设置',exact:true}).click();
    const dialog=page.getByRole('dialog',{name:'个人设置'});await dialog.getByLabel('显示名称',{exact:true}).fill('头像浏览器验收');await dialog.getByRole('button',{name:'保存资料',exact:true}).click();await expect(dialog.getByRole('status')).toHaveText('个人资料已更新');
    const image=await sharp({create:{width:400,height:200,channels:3,background:'#ddd'}}).png().toBuffer();
    await dialog.getByLabel('上传头像文件',{exact:true}).setInputFiles({name:'profile.png',mimeType:'image/png',buffer:image});await expect(dialog.getByRole('status')).toHaveText('头像已更新');
    const me=await(await context.request.get('/api/me')).json();avatarId=me.avatar.id;await expect(dialog.getByAltText('当前头像')).toBeVisible();await page.screenshot({path:info.outputPath('个人资料与头像.png')});
    await dialog.getByRole('button',{name:'删除头像',exact:true}).click();await expect(dialog.getByRole('status')).toHaveText('已恢复文字头像');await expect(dialog.getByAltText('当前头像')).toHaveCount(0);expect((await context.request.get('/api/me/avatar')).status()).toBe(404);
    await dialog.getByRole('button',{name:'账号安全',exact:true}).click();await dialog.getByLabel('当前密码',{exact:true}).fill(password);await dialog.getByLabel('新密码',{exact:true}).fill(nextPassword);await dialog.getByLabel('确认新密码',{exact:true}).fill(nextPassword);await dialog.getByRole('button',{name:'保存密码',exact:true}).click();await expect(dialog.getByRole('status')).toHaveText('密码已更新，其他设备已退出登录');await expect(dialog.getByLabel('当前密码',{exact:true})).toHaveValue('');
    expect((await context.request.delete(`/api/artifacts/${avatarId}`,{headers})).status()).toBe(200);avatarId='';
    await page.keyboard.press('Escape');await page.getByRole('button',{name:'用户菜单',exact:true}).click();await page.getByRole('button',{name:'退出登录',exact:true}).click();await expect(page.getByRole('heading',{name:'登录 AgentStudio'})).toBeVisible();await page.goBack();await expect(page.getByRole('heading',{name:'登录 AgentStudio'})).toBeVisible();expect((await context.request.get('/api/me')).status()).toBe(401);
  } finally {if(avatarId)await context.request.delete(`/api/artifacts/${avatarId}`,{headers});await context.close();}
});
