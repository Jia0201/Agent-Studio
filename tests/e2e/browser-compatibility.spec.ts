import { test,expect } from './fixtures';

test('[BROWSER-HTTP-01] 缺少 crypto.randomUUID 时模型配置页仍可打开',async({page})=>{
  await page.addInitScript(()=>{
    Object.defineProperty(Crypto.prototype,'randomUUID',{value:undefined,configurable:true});
  });
  const errors:string[]=[];
  page.on('pageerror',error=>errors.push(error.message));
  await page.goto('/#models');
  await expect(page.locator('.configuration-page')).toBeVisible();
  await expect(page.getByRole('button',{name:'公共模型厂商'}).first()).toBeVisible();
  expect(errors).not.toContain('crypto.randomUUID is not a function');
});
