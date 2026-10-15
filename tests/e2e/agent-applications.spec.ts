import { randomUUID } from 'node:crypto';
import { mkdir } from 'node:fs/promises';
import { join } from 'node:path';
import { and, eq } from 'drizzle-orm';
import type { Locator, Page } from '@playwright/test';
import { test, expect, env } from './fixtures';
import { connectDatabase, auditEvents } from '../../packages/database/index';
import { agentApplications, agentApplicationDrafts, agentApplicationCreationKeys } from '../../packages/database/agent-schema';
import type { AgentApplicationDetail } from '../../packages/contracts/agent/applications';

const evidence = 'output/playwright/agent-r2-20260922';
const headers = { origin: env.WEB_ORIGIN, 'x-studio-request': '1' };
const created: { id: string; userId: string; workspaceId: string }[] = [];
async function remember(page: Page, id: string) {
  const response = await page.request.get('/api/auth/me'); expect(response.ok()).toBeTruthy();
  const owner = await response.json() as { userId: string; workspaceId: string };
  created.push({ id, ...owner });
}
async function screenshot(page: Page, name: string) {
  await mkdir(evidence, { recursive: true });
  await page.screenshot({ path: join(evidence, `${name}.png`), fullPage: true });
}
async function noPageOverflow(page: Page) {
  const bounds = await page.evaluate(() => ({ width: window.innerWidth, rootWidth: document.documentElement.scrollWidth, bodyWidth: document.body.scrollWidth, height: window.innerHeight, rootHeight: document.documentElement.scrollHeight }));
  expect(bounds.rootWidth).toBeLessThanOrEqual(bounds.width + 1);
  expect(bounds.bodyWidth).toBeLessThanOrEqual(bounds.width + 1);
  expect(bounds.rootHeight).toBeLessThanOrEqual(bounds.height + 1);
}
async function controlFullyVisible(page: Page, control: Locator) {
  await expect(control).toBeVisible();
  const bounds = await control.boundingBox(), viewport = page.viewportSize()!;
  expect(bounds).not.toBeNull();
  expect(bounds!.x).toBeGreaterThanOrEqual(-1); expect(bounds!.y).toBeGreaterThanOrEqual(-1);
  expect(bounds!.x + bounds!.width).toBeLessThanOrEqual(viewport.width + 1);
  expect(bounds!.y + bounds!.height).toBeLessThanOrEqual(viewport.height + 1);
}

test.afterAll(async () => {
  if (!created.length) return;
  const { db, pool } = connectDatabase(env);
  try {
    for (const item of created) await db.transaction(async tx => {
      // 只清理本轮明确取得的应用 ID，并再次限定登录账户与 workspace。
      const scope = and(eq(agentApplications.id, item.id), eq(agentApplications.workspaceId, item.workspaceId), eq(agentApplications.ownerUserId, item.userId));
      const [owned] = await tx.select({ id: agentApplications.id }).from(agentApplications).where(scope).for('update');
      if (!owned) return;
      await tx.delete(auditEvents).where(and(eq(auditEvents.targetId, item.id), eq(auditEvents.workspaceId, item.workspaceId), eq(auditEvents.userId, item.userId)));
      await tx.delete(agentApplicationCreationKeys).where(and(eq(agentApplicationCreationKeys.applicationId, item.id), eq(agentApplicationCreationKeys.workspaceId, item.workspaceId), eq(agentApplicationCreationKeys.ownerUserId, item.userId)));
      await tx.delete(agentApplicationDrafts).where(and(eq(agentApplicationDrafts.applicationId, item.id), eq(agentApplicationDrafts.workspaceId, item.workspaceId), eq(agentApplicationDrafts.ownerUserId, item.userId)));
      await tx.delete(agentApplications).where(scope);
    });
  } finally { await pool.end(); }
});

test('[AGENT-R2-01] 真实创建、成员草稿保存、刷新持久化及脏稿导航保护', async ({ page }) => {
  const name = `R2 浏览器验收 ${randomUUID().slice(0, 8)}`;
  const modelRequests: string[] = [];
  page.on('request', request => { if (request.method() === 'POST' && /\/api\/(?:runs$|agent-sessions\/[^/]+\/runs)/.test(request.url())) modelRequests.push(request.url()); });
  await page.setViewportSize({ width: 1440, height: 900 });
  const loaded = page.waitForResponse(response => response.url().includes('/api/agent-applications?') && response.request().method() === 'GET');
  await page.goto('/#agent'); expect((await loaded).status()).toBe(200);
  await expect(page.getByRole('heading', { name: 'Agent 应用', exact: true })).toBeVisible();
  await expect(page.locator('.studio-sidebar')).toBeVisible();
  await expect(page.getByRole('navigation', { name: '工作台页面' }).getByRole('link', { name: 'Agent 操场', exact: true })).toHaveAttribute('aria-current', 'page');
  await screenshot(page, 'applications-1440');
  await page.getByRole('button', { name: '创建应用', exact: true }).first().click();
  await page.getByLabel('应用名称').fill(name); await page.getByLabel('业务目标').fill('验证真实草稿保存和独立成员提示词，不执行模型');
  await page.getByRole('radio', { name: /多 Agent/ }).check();
  await screenshot(page, 'create-1440');
  const creation = page.waitForResponse(response => response.url().endsWith('/api/agent-applications') && response.request().method() === 'POST');
  await page.getByRole('button', { name: '创建智能体', exact: true }).click();
  const response = await creation; expect(response.status()).toBe(201);
  const detail = await response.json() as AgentApplicationDetail; await remember(page, detail.application.id);
  expect(detail.draft.definition.members).toHaveLength(2);
  await expect(page.getByRole('heading', { name, exact: true })).toBeVisible();
  await page.getByRole('button', { name: '成员配置', exact: true }).click();
  await page.getByLabel('成员名称', { exact: true }).fill('验收协调员');
  await page.getByLabel('职责', { exact: true }).fill('分解并核验任务');
  await page.getByLabel('系统提示词', { exact: true }).fill('只使用当前成员获准访问的资源。参数测试-B-927。');
  const save = page.waitForResponse(result => result.url().endsWith(`/api/agent-applications/${detail.application.id}/draft`) && result.request().method() === 'PATCH');
  await page.getByRole('button', { name: '保存草稿', exact: true }).first().click();
  const savedResponse = await save; expect(savedResponse.status()).toBe(200);
  const saved = await savedResponse.json() as AgentApplicationDetail;
  expect(saved.draft.revision).toBe(2); expect(saved.draft.definition.members[0].systemPrompt).toContain('参数测试-B-927');
  expect(saved.draft.definition.members[1].systemPrompt).toBe('');
  await expect(page.getByText('已保存草稿', { exact: true })).toBeVisible();
  await expect(page.getByRole('button', { name: '保存草稿', exact: true }).first()).toBeVisible();
  await screenshot(page, 'member-saved-1440');
  await page.reload();
  await expect(page.getByLabel('成员名称', { exact: true })).toHaveValue('验收协调员');
  await expect(page.getByLabel('系统提示词', { exact: true })).toHaveValue('只使用当前成员获准访问的资源。参数测试-B-927。');

  // 离开 Agent 功能再从“当前应用”返回，URL 必须携带可刷新恢复的应用归属。
  await page.getByRole('button', { name: '模型实验', exact: true }).click();
  await page.getByRole('link', { name: '语言模型', exact: true }).click();
  await expect(page.getByTestId('chat-input')).toBeVisible();
  await page.locator('.sidebar-current').getByRole('link', { name, exact: true }).click();
  await expect(page).toHaveURL(new RegExp(`application=${detail.application.id}`));
  await page.getByRole('button', { name: '成员配置', exact: true }).click();
  await page.reload();
  await expect(page).toHaveURL(new RegExp(`application=${detail.application.id}`));
  await expect(page.getByLabel('成员名称', { exact: true })).toHaveValue('验收协调员');
  await expect(page.getByLabel('系统提示词', { exact: true })).toHaveValue('只使用当前成员获准访问的资源。参数测试-B-927。');

  await page.getByLabel('系统提示词', { exact: true }).fill('这条未保存的提示词必须保留');
  await page.getByRole('link', { name: '应用', exact: true }).click();
  const confirmation = page.getByRole('dialog', { name: '保留当前配置修改？' });
  await expect(confirmation).toBeVisible();
  await confirmation.getByRole('button', { name: '继续编辑', exact: true }).click();
  await expect(page.getByLabel('系统提示词', { exact: true })).toHaveValue('这条未保存的提示词必须保留');
  const server = await (await page.request.get(`/api/agent-applications/${detail.application.id}`)).json() as AgentApplicationDetail;
  expect(server.draft.definition.members[0].systemPrompt).toContain('参数测试-B-927'); expect(server.draft.revision).toBe(2);
  await page.getByRole('link', { name: '应用', exact: true }).click();
  await confirmation.getByRole('button', { name: '放弃修改并离开', exact: true }).click();
  await page.getByLabel('搜索应用').fill(name);
  await expect(page.locator('.as-app-card')).toHaveCount(1);
  await page.locator('.as-app-card').click(); await page.getByRole('button', { name: '成员配置', exact: true }).click();
  await expect(page.getByLabel('系统提示词', { exact: true })).toHaveValue('只使用当前成员获准访问的资源。参数测试-B-927。');
  expect(modelRequests).toEqual([]);
  await noPageOverflow(page);
});

for (const viewport of [{ width: 1440, height: 900 }, { width: 1280, height: 800 }, { width: 390, height: 844 }]) {
  test(`[AGENT-R2-02] ${viewport.width}px 列表、创建和成员编辑无页面溢出，保存操作可达`, async ({ page }) => {
    await page.setViewportSize(viewport);
    await page.addInitScript(() => localStorage.removeItem('studio:sidebar-open'));
    const name = `R2 尺寸 ${viewport.width} ${randomUUID().slice(0, 8)}`;
    const response = await page.request.post('/api/agent-applications', { headers: { ...headers, 'Idempotency-Key': randomUUID() }, data: { name, goal: '仅验证响应式草稿编辑，不执行模型', kind: 'single', templateKey: 'single' } });
    expect(response.status()).toBe(201);
    const detail = await response.json() as AgentApplicationDetail; await remember(page, detail.application.id);
    await page.goto('/#agent'); await page.getByLabel('搜索应用').fill(name);
    await expect(page.locator('.as-app-card')).toHaveCount(1); await noPageOverflow(page);
    for (const control of [page.getByLabel('搜索应用'), page.getByRole('button', { name: '应用状态', exact: true }), page.getByRole('button', { name: '应用排序', exact: true })]) await controlFullyVisible(page, control);
    for (const label of ['全部', '平台创建', '外部接入']) {
      const button = page.getByRole('group', { name: '应用来源' }).getByRole('button', { name: label, exact: true });
      await controlFullyVisible(page, button);
      expect(await button.evaluate(element => { const range = document.createRange(); range.selectNodeContents(element); return range.getBoundingClientRect().height; })).toBeLessThanOrEqual(24);
    }
    if (viewport.width === 390) {
      const open = page.getByRole('button', { name: '打开侧边栏', exact: true });
      await controlFullyVisible(page, open); await open.click();
      await page.getByRole('button', { name: '模型实验', exact: true }).click();
      await page.getByRole('link', { name: '语言模型', exact: true }).click();
      await expect(page.getByTestId('chat-input')).toBeVisible();
      await page.getByRole('button', { name: '展开侧边栏', exact: true }).click();
      await page.getByRole('link', { name: '应用', exact: true }).click();
      await expect(page.getByRole('heading', { name: 'Agent 应用', exact: true })).toBeVisible();
      await expect(page.locator('.as-app-card')).toHaveCount(1);
    }
    await screenshot(page, `applications-${viewport.width}`);
    await page.getByRole('button', { name: '创建应用', exact: true }).first().click();
    await expect(page.getByLabel('应用名称')).toBeVisible(); await noPageOverflow(page);
    await page.getByRole('button', { name: '创建智能体', exact: true }).scrollIntoViewIfNeeded();
    await expect(page.getByRole('button', { name: '创建智能体', exact: true })).toBeInViewport();
    await screenshot(page, `create-${viewport.width}`);
    await page.goto(`/#agent?view=member&application=${detail.application.id}`);
    await expect(page).toHaveURL(new RegExp(`application=${detail.application.id}`));
    const prompt = page.getByLabel('系统提示词', { exact: true });
    await expect(prompt).toBeVisible(); await prompt.fill(`尺寸 ${viewport.width} 的真实保存`);
    const footerSave = page.locator('.as-pane-footer').getByRole('button', { name: '保存草稿', exact: true });
    await footerSave.scrollIntoViewIfNeeded(); await expect(footerSave).toBeInViewport();
    await noPageOverflow(page);
    const saved = page.waitForResponse(result => result.url().endsWith(`/api/agent-applications/${detail.application.id}/draft`) && result.request().method() === 'PATCH');
    await footerSave.click(); expect((await saved).status()).toBe(200);
    await expect(page.getByText('已保存草稿', { exact: true })).toBeVisible();
    await expect(footerSave).toBeVisible();
    await screenshot(page, `member-${viewport.width}`);
    const final = await (await page.request.get(`/api/agent-applications/${detail.application.id}`)).json() as AgentApplicationDetail;
    expect(final.draft.definition.members[0].systemPrompt).toBe(`尺寸 ${viewport.width} 的真实保存`);
    await page.reload(); await expect(page.getByLabel('系统提示词', { exact: true })).toHaveValue(`尺寸 ${viewport.width} 的真实保存`);
    if (viewport.width === 390) {
      const chooseMember = async (memberName: string) => {
        await page.getByRole('button', { name: '当前成员', exact: true }).click();
        await page.getByRole('listbox', { name: '当前成员选项', exact: true }).getByRole('option', { name: new RegExp(`^${memberName} ·`) }).click();
      };
      await controlFullyVisible(page, page.getByRole('button', { name: '当前成员', exact: true }));
      await page.getByLabel('成员名称', { exact: true }).fill('手机成员甲');
      await prompt.fill('甲成员独立提示词，不得与乙串用');
      await page.getByRole('button', { name: '新增成员', exact: true }).click();
      await page.getByLabel('成员名称', { exact: true }).fill('手机成员乙');
      await prompt.fill('乙成员独立提示词，保留甲的设置');
      await chooseMember('手机成员甲'); await expect(prompt).toHaveValue('甲成员独立提示词，不得与乙串用');
      await chooseMember('手机成员乙'); await expect(prompt).toHaveValue('乙成员独立提示词，保留甲的设置');
      const saveMembers = page.waitForResponse(result => result.url().endsWith(`/api/agent-applications/${detail.application.id}/draft`) && result.request().method() === 'PATCH');
      await footerSave.scrollIntoViewIfNeeded(); await footerSave.click();
      const membersResponse = await saveMembers; expect(membersResponse.status()).toBe(200);
      const membersSaved = await membersResponse.json() as AgentApplicationDetail;
      expect(membersSaved.draft.definition.kind).toBe('multi'); expect(membersSaved.draft.definition.members).toHaveLength(2);
      expect(membersSaved.draft.definition.members.map(member => [member.name, member.systemPrompt])).toEqual([
        ['手机成员甲', '甲成员独立提示词，不得与乙串用'], ['手机成员乙', '乙成员独立提示词，保留甲的设置'],
      ]);
      await expect(footerSave).toBeVisible(); await page.reload();
      await chooseMember('手机成员乙'); await expect(prompt).toHaveValue('乙成员独立提示词，保留甲的设置');
      await chooseMember('手机成员甲'); await expect(prompt).toHaveValue('甲成员独立提示词，不得与乙串用');
      await noPageOverflow(page); await screenshot(page, 'member-multi-390');
    }
  });
}
