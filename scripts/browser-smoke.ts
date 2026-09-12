import { chromium } from '@playwright/test';
import { mkdir,writeFile } from 'node:fs/promises';
import { createInterface } from 'node:readline/promises';
import { loadEnvironment } from './cli';

const env=loadEnvironment(false),directory=`output/playwright/build-smoke-${new Date().toISOString().replace(/[:.]/g,'-')}`;await mkdir(directory,{recursive:true});
const browser=await chromium.launch({channel:'chrome',headless:true}),context=await browser.newContext({viewport:{width:1440,height:1000},locale:'zh-CN'}),page=await context.newPage();
const errors:string[]=[];page.on('pageerror',()=>errors.push('页面脚本运行错误'));page.on('console',m=>{if(m.type()==='error'&&!m.text().includes('401'))errors.push('非预期浏览器错误');});
try{
  await page.goto('http://127.0.0.1:3300');const captcha=page.getByRole('img',{name:'图形验证码图片'});await captcha.waitFor();await captcha.screenshot({path:directory+'/captcha.png'});
  console.log('真实图形验证码图片：'+directory+'/captcha.png');
  const input=createInterface({input:process.stdin,output:process.stdout});const code=await input.question('请输入图片中的验证码（不记录密码、Cookie或Trace）：');input.close();
  await page.getByLabel('手机号',{exact:true}).fill(env.ADMIN_PHONE??'');await page.getByLabel('密码',{exact:true}).fill(env.ADMIN_INITIAL_PASSWORD??'');await page.getByLabel('图形验证码',{exact:true}).fill(code.trim());await page.getByRole('button',{name:'登录',exact:true}).click();
  await page.getByRole('button',{name:'退出登录'}).waitFor({timeout:10000});await page.screenshot({path:directory+'/authenticated.png',fullPage:true});
  await page.getByRole('button',{name:'调试',exact:true}).click();await page.waitForTimeout(300);await page.screenshot({path:directory+'/debug.png',fullPage:true});
  await page.getByRole('button',{name:'退出登录'}).click();await page.getByRole('button',{name:'登录',exact:true}).waitFor();
  const report={status:errors.length?'FAIL':'PASS',createdAt:new Date().toISOString(),scope:'构建产物由Fastify提供、开发环境非固定真实图形验证码可视识别、私密管理员登录、调试分栏与退出；没有模型调用',errors,expectedConsole:'首次未认证的 /api/auth/me 401 属于预期',browser:browser.version(),screenshots:['authenticated.png','debug.png']};await writeFile(directory+'/results.json',JSON.stringify(report,null,2));console.log('构建浏览器报告：'+directory+'/results.json');if(errors.length)process.exitCode=1;
}finally{await context.close();await browser.close();}
