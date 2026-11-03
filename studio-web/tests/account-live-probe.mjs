// Real local Java/MySQL/MinIO integration. No route mocks; never contacts a model vendor.
import {chromium,expect} from '@playwright/test';
import {readFile,writeFile,mkdir,stat} from 'node:fs/promises';
import path from 'node:path';
const root=path.resolve('..'),state=path.join(root,'.local/v2-runtime');
const output=path.resolve('output/accounts');await mkdir(output,{recursive:true});
const account=JSON.parse(await readFile(path.join(state,'workbench-account.json'),'utf8'));
const browser=await chromium.launch({channel:'chrome',headless:true});
const context=await browser.newContext({viewport:{width:1440,height:900},deviceScaleFactor:1,locale:'zh-CN'});
const page=await context.newPage();page.setDefaultTimeout(25000);
const report={startedAt:new Date().toISOString(),mode:'Java platform / isolated remote MySQL and MinIO',checks:[],requests:[]};
page.on('response',r=>{const u=new URL(r.url());if(u.pathname.startsWith('/api/'))report.requests.push({path:u.pathname,status:r.status()});});
try{
 await page.goto('http://127.0.0.1:5180/');
 await page.getByRole('img',{name:'图形验证码图片'}).waitFor();
 await page.getByRole('img',{name:'图形验证码图片'}).screenshot({path:path.join(output,'captcha.png')});
 const started=Date.now();console.log('CAPTCHA_IMAGE_READY: studio-web/output/accounts/captcha.png; provide answer via private state captcha-answer.txt');
 let answer='';while(Date.now()-started<110000){try{const file=path.join(state,'captcha-answer.txt');if((await stat(file)).mtimeMs>started){answer=(await readFile(file,'utf8')).trim();break;}}catch{}await new Promise(r=>setTimeout(r,500));}if(!answer)throw Error('Captcha answer timeout');
 await page.getByRole('textbox',{name:'手机号',exact:true}).fill(account.phone);
 await page.getByRole('textbox',{name:'密码',exact:true}).fill(account.password);
 await page.getByRole('textbox',{name:'图形验证码',exact:true}).fill(answer);
 await page.getByRole('button',{name:'登录',exact:true}).click();
 const nav=page.getByRole('navigation',{name:'工作台页面'});await expect(nav).toBeVisible({timeout:30000});
 expect(await nav.getByRole('link').count()).toBe(17);report.checks.push('real-password-captcha-login; complete 17-menu shell');
 await nav.getByRole('link',{name:'租户与空间',exact:true}).click();
 await expect(page.getByText('默认空间',{exact:true}).last()).toBeVisible();
 await page.getByRole('button',{name:'创建空间',exact:true}).click();
 const space='Java 页面空间 '+Date.now();await page.getByRole('textbox',{name:'空间名称'}).fill(space);
 await page.getByRole('dialog').getByRole('button',{name:'保存',exact:true}).click();
 await expect(page.getByRole('dialog')).toHaveCount(0);await expect(page.getByText(space,{exact:true})).toBeVisible();
 await page.screenshot({path:path.join(output,'spaces-1440.png')});report.checks.push('space created through existing page and persisted');
 await nav.getByRole('link',{name:'系统设置',exact:true}).click();
 await page.getByRole('button',{name:'编辑资料',exact:true}).click();
 await page.getByRole('textbox',{name:'显示名称',exact:true}).fill('Java 联调管理员');
 await page.getByRole('dialog').getByRole('button',{name:'保存资料',exact:true}).click();
 await expect(page.getByText('个人资料已更新',{exact:true})).toBeVisible();
 await page.getByLabel('上传头像文件').setInputFiles(path.join(output,'captcha.png'));
 await expect(page.getByText('头像已更新',{exact:true})).toBeVisible({timeout:30000});
 report.checks.push('avatar upload response succeeded; read/display verified by resource-live-probe');
 await page.getByRole('button',{name:'关闭设置'}).click();
 await page.reload();await expect(page.getByText('Java 联调管理员',{exact:true}).first()).toBeVisible();
 await page.screenshot({path:path.join(output,'settings-1440.png')});report.checks.push('profile edit survives reload');
 await writeFile(path.join(state,'workbench-browser-state.json'),JSON.stringify(await context.storageState()),{mode:0o600});
 report.result='pass';console.log('Account browser integration passed');
}catch(e){report.result='failed';report.error=e.message.replaceAll(account.password,'[redacted]');await page.screenshot({path:path.join(output,'failure.png')});console.log('Account browser integration failed; see sanitized report');process.exitCode=1;}
finally{await writeFile(path.join(output,'report.json'),JSON.stringify(report,null,2));await browser.close();}
