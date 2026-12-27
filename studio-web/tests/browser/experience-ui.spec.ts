import { expect, test, type Page } from '@playwright/test';

const SHOT_DIR =
  process.env.EXPERIENCE_SHOT_DIR || '';

const homeId1 = '11111111-1111-4111-8111-111111111111';
const homeId2 = '11111111-1111-4111-8111-111111111112';
const homeId3 = '11111111-1111-4111-8111-111111111113';
const appId1 = '22222222-2222-4222-8222-222222222221';
const appId2 = '22222222-2222-4222-8222-222222222222';
const expId1 = 'aaaa1111-1111-4111-8111-111111111111';
const expId2 = 'bbbb2222-2222-4222-8222-222222222222';
const expId3 = 'cccc3333-3333-4333-8333-333333333333';
const sessionId1 = '44444444-4444-4444-8444-444444444441';

const mockHomes = [
  {
    id: homeId1,
    revision: 2,
    versionId: 'hv-1',
    publishedVersionId: 'hv-1',
    createdAt: '2026-12-14T10:00:00Z',
    document: {
      kind: 'mobile_home',
      name: '售后服务对话首页',
      applicationId: null,
      style: 'chatgpt',
      title: '有什么可以帮您？',
      description: '订单追踪、物流核查与退换货自助服务',
      inputPlaceholder: '输入订单号或售后问题…',
      questions: ['查物流状态', '申请退换货'],
      showHistory: true,
      showAttachments: false,
      showVoice: false,
      cardVersionIds: [],
    },
  },
  {
    id: homeId2,
    revision: 1,
    versionId: 'hv-2',
    publishedVersionId: 'hv-2',
    createdAt: '2026-12-14T09:00:00Z',
    document: {
      kind: 'mobile_home',
      name: '知识问答首页',
      applicationId: null,
      style: 'gemini',
      title: '你好，今天想查点什么？',
      description: '直连企业文档与制度库',
      inputPlaceholder: '输入关键词或问题…',
      questions: ['报销审批流程', '差旅标准'],
      showHistory: true,
      showAttachments: false,
      showVoice: false,
      cardVersionIds: [],
    },
  },
  {
    id: homeId3,
    revision: 1,
    versionId: 'hv-3',
    publishedVersionId: 'hv-3',
    createdAt: '2026-12-14T08:00:00Z',
    document: {
      kind: 'mobile_home',
      name: '豆包风格客服首页',
      applicationId: null,
      style: 'doubao',
      title: '随时为你解答',
      description: '智能分流与工单跟进',
      inputPlaceholder: '说点什么…',
      questions: ['查询工单', '联系人工'],
      showHistory: true,
      showAttachments: false,
      showVoice: false,
      cardVersionIds: [],
    },
  },
];

const mockAgents = [
  {
    id: appId1,
    name: '售后服务助手',
    goal: '查询订单与物流状态，按需协调成员处理售后问题。',
    memberCount: 3,
    icon: 'headset',
    applicationVersionId: 'av-102',
    releaseId: 'rel-102',
    deploymentId: 'dep-1',
  },
  {
    id: appId2,
    name: '制度检索助手',
    goal: '基于授权企业文档回答问题，并保留可核对的引用来源。',
    memberCount: 1,
    icon: 'book',
    applicationVersionId: 'av-201',
    releaseId: 'rel-201',
    deploymentId: 'dep-2',
  },
];

const mockExperiences = [
  {
    id: expId1,
    name: '售后服务移动体验',
    status: 'published',
    homeId: homeId1,
    applicationId: appId1,
    updatedAt: '2026-12-14T12:20:00Z',
    publishedVersion: '2',
    hasUnpublishedChanges: false,
  },
  {
    id: expId2,
    name: '员工知识库问答入口',
    status: 'draft',
    homeId: homeId2,
    applicationId: appId2,
    updatedAt: '2026-12-14T11:10:00Z',
    publishedVersion: null,
    hasUnpublishedChanges: false,
  },
  {
    id: expId3,
    name: '双十一临时活动助手',
    status: 'offline',
    homeId: homeId3,
    applicationId: appId1,
    updatedAt: '2026-12-13T18:30:00Z',
    publishedVersion: '1',
    hasUnpublishedChanges: true,
  },
];

const mockDetail = {
  experience: mockExperiences[0],
  draft: {
    revision: '5',
    name: '售后服务移动体验',
    homeId: homeId1,
    applicationId: appId1,
  },
  publication: {
    version: '2',
    homeVersionId: 'hv-1',
    applicationVersionId: 'av-102',
    accessMode: 'public',
    embedOrigins: ['https://portal.example.com'],
    url: 'https://h5.example.com/e/after-sales',
  },
};

// The first item on page 2 at size 24 has a corresponding detail fixture.
const directory = Array.from({ length: 27 }, (_, index) => {
  const serial = String(index + 1).padStart(2, '0');
  const published = index < 25;
  const home = mockHomes[index % mockHomes.length];
  return {
    home: index === 24 ? mockHomes[0] : {
      ...home,
      id: `11111111-1111-4111-8111-2222222222${serial}`,
      publishedVersionId: published ? home.versionId : null,
      document: { ...home.document, name: `${home.document.name} ${serial}` },
    },
    experience: index === 24 ? mockExperiences[0] : {
      ...mockExperiences[published ? 0 : 1],
      id: `aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaa${serial}`,
      name: `${mockExperiences[index % mockExperiences.length].name} ${serial}`,
      homeId: home.id,
    },
  };
});

function directoryPage(params: URLSearchParams, homes: boolean) {
  const page = Number(params.get('page') ?? 1);
  const pageSize = Number(params.get('pageSize') ?? 12);
  const search = params.get('search') ?? '';
  const status = params.get('status') ?? 'all';
  const matches = directory.filter(({ home, experience }) => {
    const name = homes ? home.document.name : experience.name;
    const state = homes ? (home.publishedVersionId ? 'published' : 'draft') : experience.status;
    return name.includes(search) && (status === 'all' || status === state);
  });
  const items = matches.slice((page - 1) * pageSize, page * pageSize)
    .map(row => homes ? row.home : row.experience);
  return { items, total: matches.length, page, pageSize };
}

async function installMocks(page: Page, paginated = false) {
  await page.route(/^http:\/\/127\.0\.0\.1:5199\//, async (route) => {
    const html = `<!doctype html>
<html lang="zh-CN">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width,initial-scale=1" />
<style>
  *{box-sizing:border-box}
  body{margin:0;font-family:-apple-system,BlinkMacSystemFont,"PingFang SC",sans-serif;color:#222;background:#fff;height:100vh;display:flex;flex-direction:column}
  header{display:flex;align-items:center;justify-content:space-between;min-height:58px;padding:10px 16px;border-bottom:1px solid #eee}
  .id{display:flex;align-items:center;gap:10px;min-width:0}
  .mark{width:32px;height:32px;border-radius:10px;background:#f1f3f5;display:grid;place-items:center;font-size:18px;flex:none}
  .id strong{font-size:15px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
  .actions{display:flex;align-items:center;gap:6px;flex:none}
  .actions button{width:34px;height:34px;border:0;border-radius:8px;background:transparent;font-size:18px;color:#333}
  main{flex:1;padding:34px 20px;display:flex;flex-direction:column}
  .mark.lg{width:48px;height:48px;font-size:26px;margin-bottom:18px}
  h1{margin:0 0 10px;font-size:24px;line-height:1.45;font-weight:600}
  p{margin:0;color:#7a818b;font-size:14px;line-height:1.6}
  .composer-wrap{padding:10px 14px 18px}
  .composer{display:flex;align-items:center;gap:10px;border:1px solid #dfe2e7;border-radius:24px;padding:10px 12px 10px 18px}
  .composer span{flex:1;color:#8c939e;font-size:14px}
  .send{width:36px;height:36px;border-radius:50%;background:#9ca3af;color:#fff;display:grid;place-items:center;font-size:18px}
</style>
</head>
<body>
  <header>
    <div class="id"><span class="mark">✦</span><strong>ChatGPT 风格首页</strong></div>
    <div class="actions"><button type="button" aria-label="历史">🕒</button><button type="button" aria-label="新建">＋</button></div>
  </header>
  <main>
    <span class="mark lg">✦</span>
    <h1>有什么可以帮你？</h1>
    <p>订单追踪、物流核查与退换货自助服务</p>
  </main>
  <div class="composer-wrap">
    <div class="composer"><span>输入消息</span><span class="send">↑</span></div>
  </div>
  <script>
    const nonce = 'testnonce1234567890';
    const parentOrigin = new URLSearchParams(location.search).get('parentOrigin');
    window.addEventListener('message', (e) => {
      if (e.origin !== parentOrigin || e.source !== parent || e.data?.nonce !== nonce) return;
      if (e.data.type === 'agent-studio.h5.select-session') {
        const base = {nonce, protocolVersion: 1, sessionId: e.data.sessionId};
        parent.postMessage({...base, type: 'agent-studio.h5.session-changed'}, parentOrigin);
        parent.postMessage({...base, type: 'agent-studio.h5.run-changed', runId:'run-1', status:'succeeded'}, parentOrigin);
        parent.postMessage({type:'agent-studio.h5.ack', requestId:e.data.requestId, nonce, protocolVersion:1, status:'ok'}, parentOrigin);
      }
      if (e.data.type === 'agent-studio.h5.preview-access') {
        window.parent.postMessage({ type: 'agent-studio.h5.connected', protocolVersion: 1, nonce }, parentOrigin);
      }
    });
    window.parent.postMessage({ type: 'agent-studio.h5.ready', protocolVersion: 1, experienceId: location.pathname.split('/').pop(), nonce }, parentOrigin);
  </script>
</body>
</html>`;
    return route.fulfill({ status: 200, contentType: 'text/html; charset=utf-8', body: html });
  });

  await page.route(/^https?:\/\/[^/]+\/api\//, async (route) => {
    const url = new URL(route.request().url());
    const path = url.pathname;
    const json = (body: unknown, status = 200) =>
      route.fulfill({
        status,
        contentType: 'application/json',
        body: JSON.stringify(body),
      });

    const actor = {
      userId: 'u-1',
      username: 'designer',
      displayName: '项目建设者',
      role: 'admin',
      tenantId: 't-1',
      tenantName: '示例租户',
      workspaceId: 'w-1',
      workspaceName: '零售服务项目',
      environment: 'test',
      mockEnabled: false,
    };

    if (path === '/api/runs/stream') {
      return route.fulfill({
        status: 200,
        contentType: 'text/event-stream',
        body: '',
      });
    }
    if (path === '/api/runs') {
      return json([]);
    }
    if (path === '/api/studio/resource-entry') {
      return json({
        actor,
        skills: { items: [], total: 0, page: 1, pageSize: 12 },
        mcp: { items: [], total: 0, page: 1, pageSize: 12 },
        homes: { items: mockHomes },
      });
    }
    if (path === '/api/auth/me') {
      return json(actor);
    }
    if (path === '/api/studio/experiences') {
      return json({
        ...(paginated ? directoryPage(url.searchParams, false) : {
          items: mockExperiences, total: mockExperiences.length, page: 1, pageSize: 12,
        }),
        capabilities: {
          create: true,
          preview: true,
          publish: true,
          publicVisitor: true,
          floating: false,
        },
      });
    }
    if (path === `/api/studio/experiences/${expId1}/preview-access`) {
      return json({
        accessToken: 'a'.repeat(64), experienceId: expId1, presentation: {homeId:homeId1, document:{}},
        expiresAt: new Date(Date.now() + 300_000).toISOString(),
      });
    }
    if (path === `/api/studio/experiences/${expId1}`) {
      return json(mockDetail);
    }
    if (path === `/api/studio/experiences/${expId1}/preview/sessions`) {
      const page = Number(url.searchParams.get('page'));
      const pageSize = Number(url.searchParams.get('pageSize'));
      const sessions = Array.from({length: 13}, (_, i) => ({
        sessionId: i === 0 ? sessionId1 : '44444444-4444-4444-8444-' + String(i).padStart(12, '0'),
        createdAt: new Date(Date.parse('2026-12-14T12:15:00Z') - i * 300000).toISOString(),
        experienceVersion: '0',
      }));
      return json({items: sessions.slice((page - 1) * pageSize, page * pageSize),
        page, pageSize, total: sessions.length});
    }
    if (
      path === `/api/studio/experiences/${expId1}/preview/sessions/${sessionId1}`
    ) {
      return json({
        sessionId: sessionId1,
        presentation: {
          homeId: homeId1,
          versionId: 'hv-1',
          applicationId: appId1,
          document: mockHomes[0].document,
        },
        runs: [
          {
            id: 'run-1',
            traceId: '1234567890abcdef1234567890abcdef',
            hasActions: true,
            sessionId: sessionId1,
            applicationId: appId1,
            input: '订单 B 物流停了，帮我看看',
            status: 'succeeded',
            startedAt: '2026-12-14T12:15:01.000Z',
            completedAt: '2026-12-14T12:15:03.490Z',
            modelDurationMs: 1180,
            toolDurationMs: 960,
            configurationVersion: 'av-102',
          },
        ],
      });
    }
    if (path === '/api/studio/design-documents') {
      if (url.searchParams.get('scope') === 'custom' && url.searchParams.get('kind') === 'mobile_home') {
        return json({ ...directoryPage(url.searchParams, true), templateCount: 5 });
      }
      return json({ items: mockHomes });
    }
    if (path === `/api/studio/mobile-homes/${homeId1}`) return json(mockHomes[0]);
    if (path === '/api/agent-applications') return json({ items: mockAgents });
    if (path === '/api/studio/gallery') {
      return json({ items: mockAgents, nextCursor: null });
    }
    return json({});
  });
}

async function expectNoHorizontalOverflow(page: Page) {
  await expect
    .poll(() =>
      page.evaluate(
        () =>
          document.documentElement.scrollWidth -
          document.documentElement.clientWidth
      )
    )
    .toBeLessThanOrEqual(1);
}

for (const viewport of [
  { width: 1920, height: 1080, tag: '1920' },
  { width: 1440, height: 900, tag: '1440' },
  { width: 1280, height: 720, tag: '1280' },
  { width: 390, height: 844, tag: '390' },
]) {
  for (const [path, label, field, card, action] of [
    ['/mobile-home', '首页', '搜索我的首页', '.mh-card', '编辑首页'],
    ['/experience', '体验', '搜索体验', '.ex-experience-card', '进入体验'],
  ]) {
    test(`${label}分页、筛选和详情返回 (${viewport.width}x${viewport.height})`, async ({ page }) => {
      await page.setViewportSize({ width: viewport.width, height: viewport.height });
      await installMocks(page, true);
      await page.goto(path);
      const cards = page.locator(card);
      const pager = page.getByRole('navigation', { name: `${label}分页` });
      const previous = pager.getByRole('button', { name: `${label}上一页` });
      const next = pager.getByRole('button', { name: `${label}下一页` });
      const size = pager.getByRole('button', { name: `${label}每页数量` });
      const total = pager.getByText('共 27 项', { exact: true });
      await expect(size).toHaveText('每页 12 项', { timeout: 15_000 });
      await expect(cards).toHaveCount(12);
      await expect(previous).toBeDisabled();
      for (const control of [total, size, previous, next]) {
        await expect(control).toBeInViewport({ ratio: 0.99 });
      }
      await expectNoHorizontalOverflow(page);
      if (SHOT_DIR) await page.screenshot({ path: `${SHOT_DIR}${path}-paging-${viewport.tag}.png` });

      await cards.last().scrollIntoViewIfNeeded();
      await expect(next).toBeInViewport({ ratio: 0.99 });
      await next.click();
      await expect(pager).toContainText('2 / 3');
      await expect(page).toHaveURL(url => url.searchParams.get('page') === '2');
      await expect(cards.first().getByRole('heading', { name: / 13$/ })).toBeVisible();
      await expect(cards.first()).toBeInViewport();
      await size.click();
      await expect(page.getByRole('option', { name: '每页 48 项' })).toBeVisible();
      await page.getByRole('option', { name: '每页 24 项' }).click();
      await expect(previous).toBeDisabled();
      await expect(cards).toHaveCount(24);
      await next.click();
      await expect(cards).toHaveCount(3);
      await expect(next).toBeDisabled();
      await cards.first().getByRole('button', { name: action }).click();
      await page.getByRole('button', { name: '返回', exact: true }).click();
      await expect(pager).toContainText('2 / 2');
      await expect(size).toHaveText('每页 24 项');
      await expect(page).toHaveURL(url => url.pathname === path
        && url.searchParams.get('page') === '2' && url.searchParams.get('pageSize') === '24');

      await page.getByRole('button', { name: `${label}发布状态` }).click();
      await page.getByRole('option', { name: '已发布' }).click();
      await expect(pager).toContainText('共 25 项');
      await expect(previous).toBeDisabled();
      await expect(cards).toHaveCount(24);
      await next.click();
      await expect(cards).toHaveCount(1);
      await page.getByLabel(field).fill('01');
      await expect(pager).toContainText('1 / 1');
      await expect(page).toHaveURL(({ searchParams }) =>
        searchParams.get('search') === '01' && searchParams.get('status') === 'published'
        && (searchParams.get('page') ?? '1') === '1');
      await expect(cards.getByRole('heading', { name: / 01$/ })).toBeVisible();
      await expect(previous).toBeDisabled();
      await expect(next).toBeDisabled();
    });
  }

  test(`智能体验列表与工作台布局验收 (${viewport.width}x${viewport.height})`, async ({
    page,
  }) => {
    await page.setViewportSize({
      width: viewport.width,
      height: viewport.height,
    });
    page.on('pageerror', (err) => console.error('[PAGEERROR]', err.message));
    await installMocks(page);

    await page.goto('/experience');
    await expect(page.getByText('售后服务移动体验')).toBeVisible({ timeout: 15000 });
    await expect(page.getByText('员工知识库问答入口')).toBeVisible();
    await expectNoHorizontalOverflow(page);

    if (SHOT_DIR) {
      await page.screenshot({
        path: `${SHOT_DIR}/exp-list-${viewport.tag}.png`,
      });
    }

    // 进入体验工作台
    await page.getByRole('button', { name: '进入体验' }).first().click();
    await expect(page.getByText('体验配置')).toBeVisible();
    await expect(page.getByRole('button', { name: '新建对话', exact: true })).toBeEnabled();
    await expect(page.getByText('手机预览已连接')).toHaveCount(0);
    await expect(page.getByText('当前配置版本')).toHaveCount(0);
    const open = page.getByRole('button', { name: '展开对话记录' });
    if (viewport.width < 1120) await open.click();
    const sidebar = page.getByRole('complementary', { name: '当前体验对话记录' });
    const pager = sidebar.getByRole('navigation', { name: '对话记录分页' });
    await expect(pager).toContainText('1 / 2');
    await sidebar.getByRole('button', { name: '对话记录下一页' }).click();
    await expect(pager).toContainText('2 / 2');
    await expect(sidebar.locator('.ex-history-item')).toHaveCount(1);
    await sidebar.getByRole('button', { name: '对话记录每页数量' }).click();
    await page.getByRole('option', { name: '每页 24 项' }).click();
    await expect(pager).toContainText('1 / 1');
    await sidebar.getByRole('button', { name: '折叠对话记录' }).click();
    await expect(sidebar).toBeHidden();
    await open.click();
    await sidebar.locator('.ex-history-item').first().click();
    await expect(page.getByText('执行过程')).toBeVisible();
    await expect(page.getByText('2.49 s')).toBeVisible();
    await expect(page.getByText('Trace ID', {exact: true})).toBeVisible();
    await expect(page.getByText('Session ID', {exact: true})).toBeVisible();
    await expectNoHorizontalOverflow(page);

    // 桌面视口检查手机框完整落在视口内且内部 iframe 保持真实 393px 视口宽度不被挤歪
    if (viewport.width >= 1280) {
      await expect(page.locator('.h5-connection')).toHaveCount(0);
      const box = await page.locator('.ex-phone-stage .h5-device-scaler').boundingBox();
      expect(box).not.toBeNull();
      expect(box!.y + box!.height).toBeLessThanOrEqual(viewport.height + 2);
      const iframeWidth = await page
        .locator('.ex-phone-stage iframe')
        .evaluate((node) => (node as HTMLIFrameElement).clientWidth);
      expect(iframeWidth).toBe(393);
    }

    if (SHOT_DIR) {
      await page.screenshot({
        path: `${SHOT_DIR}/exp-workspace-${viewport.tag}.png`,
      });
    }

    // 打开更换智能体与发布弹窗验收（仅 1440 截图）
    if (viewport.tag === '1440') {
      await page.getByRole('button', { name: '更换智能体' }).click();
      await expect(page.getByRole('dialog')).toBeVisible();
      if (SHOT_DIR) {
        await page.screenshot({
          path: `${SHOT_DIR}/exp-agent-dialog-1440.png`,
        });
      }
      await page.getByRole('button', { name: '取消' }).click();

      await page.getByRole('button', { name: '发布', exact: true }).click();
      await expect(page.getByText('发布与嵌入')).toBeVisible();
      if (SHOT_DIR) {
        await page.screenshot({
          path: `${SHOT_DIR}/exp-publish-dialog-1440.png`,
        });
      }
      await page.getByRole('button', { name: '关闭', exact: true }).click();
    }
  });
}

// Optional integration with a real H5 build compiled for the isolated Playwright parent.
// Only the platform API and model responses are controlled. Hold each network boundary
// until the preceding UI state is observable so a buffered or replayed response fails.
if (process.env.EXPERIENCE_H5_DIST) {
  test('独立 H5 首发即时上屏、单连接分片回复、终态推送和拒绝恢复', async ({page}) => {
    const {once} = await import('node:events');
    const {readFileSync} = await import('node:fs');
    const {createServer} = await import('node:http');
    const {join} = await import('node:path');
    const fixture = JSON.parse(readFileSync('../studio-contracts/fixtures/experience-reply-delta-v1.json', 'utf8'));
    const {runId, sessionId, nextCursor} = fixture.validStates[0];
    const presentation = {homeId:homeId1, applicationId:appId1, versionId:'hv-1', document:{
      ...mockHomes[0].document, style:'deepseek', name:'售后服务助手', description:'', questions:[], showHistory:true,
    }};
    const input = '请帮我看一下附件';
    const queued = {id:runId, sessionId, input, status:'queued', lastSequence:'0'};
    const run = {id:runId, sessionId, status:'running', result:null, createdAt:new Date().toISOString(),
      lastSequence:'1', attachments:[{id:appId1, name:'订单.txt', size:5, sha256:'a'.repeat(64)}]};
    const done = {...run, status:'succeeded', lastSequence:nextCursor, result:{text:'你好，已收到订单。'}};
    let releaseReceipt!: () => void;
    const receipt = new Promise<void>(resolve => {releaseReceipt = resolve;});
    const cursors: string[] = [];
    // Serve the subscription on the H5 origin. route.fulfill would buffer the whole response.
    const eventsPath = '/api/mobile/experience-channel/sessions/' + sessionId + '/events';
    const accessToken = 'b'.repeat(64);
    const frame = (type:'delta'|'state', value:unknown) => `event: ${type}\ndata: ${JSON.stringify(value)}\n\n`;
    let stream!: import('node:http').ServerResponse;
    const server = createServer((request, response) => {
      const url = new URL(request.url!, 'http://127.0.0.1');
      cursors.push(url.searchParams.get('after')!);
      if (request.method !== 'GET' || url.pathname !== eventsPath || request.headers.accept !== 'text/event-stream' ||
        request.headers.authorization !== 'Bearer ' + accessToken ||
        url.searchParams.get('runId') !== runId || cursors.length !== 1) {
        response.writeHead(400).end();
        return;
      }
      stream = response;
      stream.writeHead(200, {'Content-Type':'text/event-stream; charset=utf-8', 'Cache-Control':'no-store'});
      stream.write(frame('state', {runId, sessionId, nextCursor:run.lastSequence, run}));
    });
    page.once('close', () => {
      releaseReceipt();
      server.close();
      server.closeAllConnections();
    });
    server.listen(5199, '127.0.0.1');
    await once(server, 'listening');
    let submissions = 0, lists = 0, details = 0, restores = 0;
    const bootstrap: string[] = [];
    page.on('request', request => {
      const leaf = new URL(request.url()).pathname.split('/').at(-1)!;
      if (['preview-tickets', 'preview-access', 'exchange', 'presentation'].includes(leaf)) bootstrap.push(leaf);
    });
    await installMocks(page);
    await page.route('**/api/studio/experiences/*/preview-access', route => {
      const input = route.request().postDataJSON();
      expect(Object.keys(input).sort()).toEqual(['audienceOrigin', 'expectedRevision']);
      return route.fulfill({json:{experienceId:expId1, accessToken,
        expiresAt:new Date(Date.now()+900000).toISOString(), presentation}});
    });
    await page.route('**/api/studio/experiences/*/preview/sessions**', route => {
      const path = new URL(route.request().url()).pathname;
      if (path.endsWith('/sessions')) {
        lists++;
        if (!submissions) return route.fulfill({json:{page:1, pageSize:12, total:0, items:[]}});
        return route.fulfill({json:{page:1, pageSize:12, total:1, items:[
          {sessionId, createdAt:run.createdAt, experienceVersion:'0'},
        ]}});
      }
      details++;
      return route.fulfill({json:{sessionId, presentation, runs:[{...done, input, applicationId:appId1,
        traceId:'1234567890abcdef1234567890abcdef', durationMs:2450}]}});
    });
    await page.route(/^http:\/\/127\.0\.0\.1:5199\//, async route => {
      const request = route.request();
      const url = new URL(request.url());
      if (url.pathname.startsWith('/preview/') || /^\/assets\/[\w.-]+$/.test(url.pathname)) {
        const path = url.pathname.startsWith('/preview/') ? 'index.html' : url.pathname.slice(1);
        return route.fulfill({path:join(process.env.EXPERIENCE_H5_DIST!, path)});
      }
      const path = url.pathname.replace('/api/mobile/experience-channel', '');
      if (path === '/agent-session-files') return route.fulfill({json:{enabled:true, scriptFiles:false}});
      if (path === '/runs') {
        submissions++;
        if (submissions > 1) {
          expect(request.postDataJSON()).not.toHaveProperty('fileAccess');
          return route.fulfill({status:400,json:{code:'INVALID_MESSAGE'}});
        }
        expect(request.postDataJSON()).toMatchObject({fileAccess:true, attachments:[{name:'订单.txt'}]});
        await receipt;
        return route.fulfill({status:202,json:{accepted:true, sessionId, run:queued, presentation}});
      }
      if (path === '/sessions/' + sessionId) {
        restores++;
        return route.fulfill({json:{sessionId, presentation, runs:[{...done,input}]}});
      }
      if (url.pathname === eventsPath) return route.continue();
      return route.fulfill({status:404, json:{}});
    });
    await page.goto('/experience?experience=' + expId1);
    const h5 = page.frameLocator('.ex-phone-stage iframe');
    const field = h5.getByRole('textbox', {name:'消息'});
    const send = h5.getByRole('button', {name:'发送消息'});
    await expect(field, '请使用允许当前工作台来源的 H5 构建（VITE_STUDIO_PARENT_ORIGINS）').toBeVisible();
    await field.fill(input);
    const picker = h5.getByRole('button',{name:'添加附件'});
    await picker.click();
    await h5.getByRole('button',{name:'本轮生成文件'}).click();
    await h5.getByRole('button',{name:'取消本轮生成文件'}).click();
    await picker.click();
    await h5.locator('input[type=file]').setInputFiles({name:'订单.txt', mimeType:'text/plain', buffer:Buffer.from('hello')});
    await expect(h5.getByText('订单.txt')).toBeVisible();
    await send.click();
    await expect(field).toHaveValue('');
    await expect(h5.locator('.user-message')).toHaveText(input);
    await expect(h5.locator('.user-message + .sent-files')).toContainText('订单.txt');
    await expect(h5.locator('body')).not.toContainText('附件仅本轮授权');
    releaseReceipt();
    const reply = h5.locator('.assistant-message');
    await expect(h5.getByRole('button', {name:'下载附件 订单.txt'})).toBeVisible();
    stream.write(frame('delta', fixture.valid[0]));
    await expect(reply).toHaveText('你');
    stream.write(frame('delta', fixture.valid[1]));
    await expect(reply).toHaveText('你好');
    await expect(page.getByText('正在回复', {exact:true})).toBeVisible();
    expect(details).toBe(0);
    if (SHOT_DIR) await page.screenshot({path:SHOT_DIR + '/h5-stream.png'});
    stream.end(frame('state', {runId, sessionId, nextCursor, run:done}));
    await expect(reply).toHaveText(done.result.text);
    await expect(page.getByText('2.45 s')).toBeVisible();
    await expect.poll(() => lists).toBe(2);
    expect({submissions, details, restores, cursors}).toEqual({
      submissions:1, details:1, restores:0, cursors:['0'],
    });
    if (SHOT_DIR) await page.screenshot({path:SHOT_DIR + '/h5-complete.png'});
    await page.reload();
    await expect(reply).toHaveText(done.result.text);
    expect(restores).toBe(1);
    await field.fill('保留这条消息');
    await send.click();
    await expect(h5.getByRole('alert')).toBeVisible();
    await expect(field).toHaveValue('保留这条消息');
    expect(submissions).toBe(2);
    await page.getByRole('button', {name:'新建对话', exact:true}).click();
    await expect(field).toHaveValue('');
    await expect(reply).toHaveCount(0);
    await expect(page).not.toHaveURL(/session=/);
    expect(bootstrap).toEqual(['preview-access', 'preview-access']);
    expect(lists).toBe(3); // First open, new conversation, explicit page reload.
    expect(restores).toBe(1);
    expect(cursors).toEqual(['0']);
  });
}
