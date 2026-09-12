import { randomUUID } from 'node:crypto';
import { test, expect, env } from './fixtures';

test('[SHELL-01][SELECT-01] 菜单顺序、统一头部、账户位置与自定义下拉',async({page})=>{
  await page.setViewportSize({width:1440,height:900});await page.goto('/#chat');
  const menuLinks=page.locator('.sidebar nav a');await expect(menuLinks).toHaveCount(10);
  expect((await menuLinks.allTextContents()).map(value=>value.replace(/\s+/g,''))).toEqual(['语言模型','视觉模型','图像编辑','音频编辑','视频编辑','提示词','模型配置','历史记录','统计','AgentStudio预览']);
  await expect(page.getByText('提示词模板',{exact:true})).toHaveCount(0);await expect(page.getByRole('link',{name:'向量',exact:true})).toHaveCount(0);
  await expect(page.locator('.chat-topbar').getByRole('button',{name:'用户菜单'})).toHaveCount(0);await expect(page.locator('.sidebar-footer').getByRole('button',{name:'用户菜单'})).toBeVisible();
  for(const route of ['chat','text','image','audio','video','prompts','models','history','usage','agent']){await page.goto(`/#${route}`);const bar=page.locator('.chat-topbar:visible');await expect(bar).toHaveCount(1);expect(Math.round((await bar.boundingBox())!.height)).toBe(56);await expect(page.locator('select')).toHaveCount(0);expect(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1)).toBe(true);}
  await page.goto('/#prompts');const scene=page.getByRole('button',{name:'提示词场景筛选'});await scene.click();await expect(page.getByRole('listbox',{name:'提示词场景筛选选项'})).toBeVisible();await page.keyboard.press('ArrowDown');await page.keyboard.press('Escape');await expect(scene).toBeFocused();
  await page.getByRole('button',{name:'关闭侧边栏'}).click();await expect(page.locator('.sidebar-footer').getByRole('button',{name:'用户菜单'})).toBeVisible();expect(Math.round((await page.locator('.sidebar').boundingBox())!.width)).toBe(64);
});

test('[PROMPT-SELECT-01] 空结果中新建真实提示词并插入正确输入框',async({page})=>{
  const name=`即时提示词-${randomUUID().slice(0,8)}`;let id='';
  try{await page.goto('/#chat');await expect(page.getByRole('button',{name:'添加附件'})).toBeVisible();await expect(page.getByRole('button',{name:'选择提示词'})).toBeVisible();await page.getByRole('button',{name:'选择提示词'}).click();const picker=page.getByRole('dialog',{name:'选择提示词'});await picker.getByLabel('搜索提示词').fill(name);await expect(picker.getByText('没有找到符合条件的提示词')).toBeVisible();await picker.getByRole('button',{name:'新建提示词'}).click();const editor=page.getByRole('dialog',{name:'新建提示词'});await editor.getByLabel('提示词名称').fill(name);await editor.getByRole('button',{name:'提示词内容'}).click();await editor.getByLabel('提示词内容').fill('这是一条即时创建的真实提示词');const created=page.waitForResponse(response=>response.url().endsWith('/api/prompt-templates')&&response.request().method()==='POST');await editor.getByRole('button',{name:'保存'}).click();const response=await created;expect(response.status()).toBe(200);id=(await response.json()).id;await expect(picker).toBeVisible();await expect(picker.locator('.prompt-picker-item')).toContainText(name);await picker.locator('.prompt-picker-item').click();await expect(picker.getByText('这是一条即时创建的真实提示词')).toBeVisible();await picker.getByRole('button',{name:'确认插入'}).click();await expect(page.getByTestId('chat-input')).toHaveValue('这是一条即时创建的真实提示词');await expect(page.getByTestId('chat-input')).toBeFocused();await expect(page.locator('.answer')).toHaveCount(0);}finally{if(id)await page.request.delete(`/api/prompt-templates/${id}`,{headers:{origin:env.WEB_ORIGIN,'x-studio-request':'1'}});}
});

test('[SETTINGS-02] 设置弹窗固定头部与内容独立滚动',async({page})=>{
  await page.setViewportSize({width:1024,height:768});await page.goto('/#chat');await page.getByRole('button',{name:'用户菜单'}).click();await page.getByRole('button',{name:'个人设置'}).click();const dialog=page.getByRole('dialog',{name:'个人设置'}),header=dialog.locator('.dialog-heading'),body=dialog.locator('.settings-body');await expect(dialog).toHaveCSS('overflow','hidden');expect(await body.evaluate(node=>getComputedStyle(node).overflowY)).toBe('auto');const before=(await header.boundingBox())!.y;await body.evaluate(node=>{node.scrollTop=node.scrollHeight;});expect((await header.boundingBox())!.y).toBe(before);await page.keyboard.press('Escape');await expect(dialog).toHaveCount(0);await expect(page.getByRole('button',{name:'用户菜单'})).toBeFocused();
});
