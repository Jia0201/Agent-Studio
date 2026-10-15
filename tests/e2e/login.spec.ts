import { test,expect } from '@playwright/test';
import { loadEnvironment } from '../../scripts/cli';
const env=loadEnvironment(true);
test('[AUTH-01][AUTH-09][UI-02] 中文登录、验证码刷新、密码显隐与真实退出',async({page},info)=>{
  await page.goto('/');await expect(page.getByRole('heading',{name:'登录 AgentStudio'})).toBeVisible();
  const titleBox=(await page.getByRole('heading',{name:'登录 AgentStudio'}).boundingBox())!,symbolBox=(await page.locator('.login-symbol').boundingBox())!;
  expect(symbolBox.x+symbolBox.width).toBeLessThan(titleBox.x);expect(Math.abs(symbolBox.y+symbolBox.height/2-((await page.locator('.login-heading').boundingBox())!.y+(await page.locator('.login-heading').boundingBox())!.height/2))).toBeLessThanOrEqual(1);
  await page.screenshot({path:info.outputPath('登录页.png'),fullPage:true});
  const first=await page.getByAltText('图形验证码图片').getAttribute('src');await page.getByRole('button',{name:'刷新验证码',exact:true}).click();await expect(page.getByAltText('图形验证码图片')).not.toHaveAttribute('src',first!);
  await page.context().grantPermissions(['clipboard-read','clipboard-write']);await page.evaluate(value=>navigator.clipboard.writeText(value),env.ADMIN_PHONE!.replace(/^\+86/,''));await page.getByLabel('手机号',{exact:true}).focus();await page.keyboard.press('Meta+V');await expect(page.getByLabel('手机号',{exact:true})).toHaveValue(env.ADMIN_PHONE!.replace(/^\+86/,''));await page.getByLabel('密码',{exact:true}).fill(env.ADMIN_INITIAL_PASSWORD!);
  await page.getByRole('button',{name:'显示密码',exact:true}).click();await expect(page.getByLabel('密码',{exact:true})).toHaveAttribute('type','text');await page.getByRole('button',{name:'隐藏密码',exact:true}).click();await expect(page.getByLabel('密码',{exact:true})).toHaveAttribute('type','password');
  await page.getByLabel('图形验证码',{exact:true}).fill('WRNG');await page.getByRole('button',{name:'登录',exact:true}).click();await expect(page.getByRole('alert')).toContainText('验证码');
  // 截图前主动清空密码，登录场景全程不录制 Trace。
  await page.getByLabel('密码',{exact:true}).fill('');await page.screenshot({path:info.outputPath('登录错误.png'),fullPage:true});
  await page.getByLabel('密码',{exact:true}).fill(env.ADMIN_INITIAL_PASSWORD!);await page.getByLabel('图形验证码',{exact:true}).fill('T3ST');await page.getByRole('button',{name:'登录',exact:true}).click();await expect(page.getByRole('complementary',{name:'主导航'})).toBeVisible();
  await page.getByRole('button',{name:'用户菜单',exact:true}).first().click();await page.getByRole('button',{name:'退出登录',exact:true}).click();await expect(page.getByRole('heading',{name:'登录 AgentStudio'})).toBeVisible();expect((await page.request.get('/api/deployments')).status()).toBe(401);
});
test('[AUTH-09][UI-01] 验证码网络失败中文反馈与390窄屏登录',async({page},info)=>{
  await page.setViewportSize({width:390,height:844});await page.route('**/api/auth/captcha',route=>route.abort('failed'));await page.goto('/');await expect(page.getByRole('alert')).toBeVisible();await expect(page.getByRole('button',{name:'登录',exact:true})).toBeDisabled();
  expect(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1)).toBe(true);await page.screenshot({path:info.outputPath('窄屏验证码错误.png'),fullPage:true});
  const title=(await page.getByRole('heading',{name:'登录 AgentStudio'}).boundingBox())!,symbol=(await page.locator('.login-symbol').boundingBox())!;expect(symbol.x+symbol.width).toBeLessThan(title.x);expect(symbol.x).toBeGreaterThanOrEqual(0);
});
test('[AUTH-09] 登录POST网络失败给出中文反馈并允许恢复提交',async({page})=>{
  await page.goto('/');await page.getByLabel('手机号',{exact:true}).fill(env.ADMIN_PHONE!.replace(/^\+86/,''));await page.getByLabel('密码',{exact:true}).fill(env.ADMIN_INITIAL_PASSWORD!);await page.getByLabel('图形验证码',{exact:true}).fill('T3ST');await page.route('**/api/auth/login/password',route=>route.abort('failed'));await page.getByRole('button',{name:'登录',exact:true}).click();await expect(page.getByRole('alert')).toContainText(/[\u4e00-\u9fff]/);await expect(page.getByRole('button',{name:'登录',exact:true})).toBeEnabled();await page.unroute('**/api/auth/login/password');await page.getByLabel('图形验证码',{exact:true}).fill('T3ST');await page.getByRole('button',{name:'登录',exact:true}).click();await expect(page.getByRole('complementary',{name:'主导航'})).toBeVisible();
});
