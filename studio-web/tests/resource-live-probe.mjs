// Real Java APIs and isolated test infrastructure; no vendor inference or mocked routes.
import {chromium,expect} from '@playwright/test';
import {readFile,writeFile,mkdir} from 'node:fs/promises';
import {createHash} from 'node:crypto';
import path from 'node:path';
const root=path.resolve('..'), state=path.join(root,'.local/v2-runtime');
const output=path.resolve('output/resources',new Date().toISOString().replaceAll(':','-'));await mkdir(output,{recursive:true});
const fingerprint=async p=>createHash('sha256').update(await readFile(p)).digest('hex');
const browser=await chromium.launch({channel:'chrome',headless:true});
const context=await browser.newContext({storageState:path.join(state,'workbench-browser-state.json'),viewport:{width:1440,height:900},deviceScaleFactor:1,locale:'zh-CN'});
const page=await context.newPage();page.setDefaultTimeout(30000);
const report={startedAt:new Date().toISOString(),scriptSha256:await fingerprint('tests/resource-live-probe.mjs'),jarSha256:await fingerprint('../studio-platform-java/target/studio-platform-java-0.1.0.jar'),checks:[],requests:[]};
page.on('response',r=>{const u=new URL(r.url());if(u.pathname.startsWith('/api/'))report.requests.push({method:r.request().method(),path:u.pathname,status:r.status()});});
try{
 await page.goto('http://127.0.0.1:5180/');
 const nav=page.getByRole('navigation',{name:'工作台页面'});await expect(nav).toBeVisible();
 await page.getByRole('button',{name:'用户菜单',exact:true}).first().click();await page.getByRole('button',{name:'个人设置',exact:true}).click();
 const avatar=page.getByRole('img',{name:'当前头像',exact:true});await expect(avatar).toBeVisible();
 await expect.poll(()=>avatar.evaluate(i=>i.complete&&i.naturalWidth>0)).toBe(true);
 const avatarUrl=await avatar.getAttribute('src');const response=await context.request.get('http://127.0.0.1:5180'+avatarUrl);expect(response.status()).toBe(200);expect(response.headers()['content-type']).toContain('image/png');
 const anonymous=await browser.newContext();expect((await anonymous.request.get('http://127.0.0.1:5180'+avatarUrl)).status()).toBe(401);await anonymous.close();
 await page.screenshot({path:path.join(output,'avatar-1440.png')});report.checks.push('avatar loaded complete/naturalWidth > 0; authenticated PNG 200; anonymous 401');
 await page.getByRole('button',{name:'关闭设置'}).click();
 await nav.getByRole('link',{name:'模型管理',exact:true}).click();
 await page.getByRole('button',{name:'公共模型厂商',exact:true}).first().click();
 await expect(page.getByRole('dialog').getByText('DeepSeek',{exact:true})).toBeVisible();await page.screenshot({path:path.join(output,'catalog-1440.png')});
 await page.getByRole('button',{name:'关闭公共模型厂商'}).click();report.checks.push('public provider catalogue returned and rendered');
 await page.getByRole('button',{name:'添加自定义厂商',exact:true}).first().click();
 await page.getByRole('textbox',{name:'名称',exact:true}).fill('Java 受控厂商 '+Date.now());
 await page.getByRole('textbox',{name:'Base URL',exact:true}).fill('https://controlled.example.test/v1');
 await page.getByRole('textbox',{name:'API Key',exact:true}).fill('synthetic-resource-only-no-vendor-access');
 await page.getByRole('button',{name:'保存配置',exact:true}).click();await expect(page.getByText('配置已保存',{exact:true})).toBeVisible();report.checks.push('custom provider and encrypted credential saved through existing form');
 await page.getByRole('button',{name:'模型配置',exact:true}).click();await page.getByRole('button',{name:'新增模型配置',exact:true}).click();
 await page.getByRole('textbox',{name:'名称',exact:true}).fill('Java 受控语言模型');await page.getByRole('textbox',{name:'模型 ID',exact:true}).fill('controlled-chat');
 await page.getByRole('button',{name:'保存配置',exact:true}).click();await expect(page.getByText('配置已保存',{exact:true})).toBeVisible();
 await expect(page.getByText('Java 受控语言模型',{exact:true})).toBeVisible();
 await expect(page.getByRole('columnheader',{name:'Agent 执行',exact:true})).toHaveCount(0);await page.screenshot({path:path.join(output,'models-1440.png')});report.checks.push('model configuration saved and listed without Agent capability gate');
 report.result='pass';
}catch(e){report.result='failed';report.error=e.message;await page.screenshot({path:path.join(output,'failure.png')});process.exitCode=1;}
finally{report.endedAt=new Date().toISOString();await writeFile(path.join(output,'report.json'),JSON.stringify(report,null,2));console.log(JSON.stringify({result:report.result,output,checks:report.checks,error:report.error}));await browser.close();}
