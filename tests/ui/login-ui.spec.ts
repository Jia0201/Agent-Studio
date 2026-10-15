import { test, expect } from '@playwright/test';

test.beforeEach(async ({ page }) => {
  let challenge = 0;
  await page.route('**/api/**', route => {
    const path = new URL(route.request().url()).pathname;
    if (path === '/api/auth/captcha') return route.fulfill({ json: {
      challengeId: String(++challenge).padStart(64, '0'),
      image: `data:image/svg+xml,${encodeURIComponent('<svg xmlns="http://www.w3.org/2000/svg" width="130" height="42"><text x="10" y="30">T3ST</text></svg>')}`,
    } });
    return route.fulfill({ status: 401, json: { message: '请登录后继续' } });
  });
});

for (const [width, height] of [[1440, 900], [1280, 800], [1024, 768], [390, 844]]) {
  test(`登录品牌、左侧 Logo 与无溢出布局 ${width}`, async ({ page }, info) => {
    await page.setViewportSize({ width, height });
    await page.goto('/');
    await expect(page).toHaveTitle('AgentStudio · 智能体工作台');
    const heading = page.getByRole('heading', { name: '登录 AgentStudio', exact: true });
    await expect(heading).toBeVisible();
    await expect(page.locator('.login-brand')).toContainText('AgentStudio');
    await expect(page.getByText('仅限已开通的工作空间成员使用')).toHaveCount(0);
    await expect(page.getByText(/AI Studio|模型实验工作台/)).toHaveCount(0);
    await expect(page.locator('.login-symbol svg rect')).toHaveCount(4);
    const logo = (await page.locator('.login-symbol').boundingBox())!;
    const text = (await page.locator('.login-heading-copy').boundingBox())!;
    expect(logo.x + logo.width).toBeLessThan(text.x);
    expect(Math.abs(logo.y + logo.height / 2 - text.y - text.height / 2)).toBeLessThanOrEqual(1);
    const form = (await page.locator('.login-form').boundingBox())!;
    expect(Math.abs(form.x + form.width / 2 - width / 2)).toBeLessThanOrEqual(1);
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth + 1)).toBe(true);
    await page.screenshot({ path: info.outputPath(`登录页-${width}.png`), fullPage: true });
  });
}

test('登录服务结构未就绪时展示明确错误、刷新验证码并允许重试', async ({ page }) => {
  let loginRequests = 0;
  await page.route('**/api/auth/login/password', route => {
    loginRequests++;
    return route.fulfill({ status: 503, json: { code: 'DATABASE_SCHEMA_NOT_READY', message: '数据库结构未就绪，请由管理员执行当前版本的数据库迁移后重试' } });
  });
  await page.goto('/');
  await page.getByLabel('手机号', { exact: true }).fill('13800000000');
  await page.getByLabel('密码', { exact: true }).fill('ui-fixture-password');
  await page.getByRole('button', { name: '显示密码', exact: true }).click();
  await expect(page.getByLabel('密码', { exact: true })).toHaveAttribute('type', 'text');
  await page.getByRole('button', { name: '隐藏密码', exact: true }).click();
  await page.getByLabel('图形验证码', { exact: true }).fill('T3ST');
  await page.getByRole('button', { name: '登录', exact: true }).click();
  await expect(page.getByRole('alert')).toContainText('数据库结构未就绪');
  await expect(page.getByLabel('图形验证码', { exact: true })).toHaveValue('');
  await expect(page.getByRole('button', { name: '登录', exact: true })).toBeEnabled();
  await expect(page.getByRole('heading', { name: '登录 AgentStudio' })).toBeVisible();
  expect(loginRequests).toBe(1);
});

test('验证码服务失败时禁止提交，恢复后可以重新加载', async ({ page }) => {
  await page.route('**/api/auth/captcha', route => route.abort('failed'));
  await page.goto('/');
  await expect(page.getByRole('alert')).toContainText('网络连接失败');
  await expect(page.getByRole('button', { name: '登录', exact: true })).toBeDisabled();
  await page.unroute('**/api/auth/captcha');
  await page.getByRole('button', { name: '刷新验证码', exact: true }).click();
  await expect(page.getByAltText('图形验证码图片')).toBeVisible();
  await expect(page.getByRole('button', { name: '登录', exact: true })).toBeEnabled();
  await expect(page.getByRole('alert')).toHaveCount(0);
});
