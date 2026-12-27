import { expect, test } from '@playwright/test';
import { uiFixture } from './ui-fixtures';

const id = '10000000-0000-4000-9000-000000000011';
const digest = 'a'.repeat(64);
const mcpDetail = {
  workspace: {
    id,
    name: 'OpenStreetMap · 地图查询',
    sourceType: 'remote_mcp',
    status: 'published',
    toolsEnabled: 2,
    publishedVersion: '2',
    updatedAt: '2026-12-23T09:42:40Z',
    connection: {
      status: 'connected',
      configurationDigest: digest,
      outdated: false,
      observedAt: '2026-12-23T09:42:40Z',
    },
  },
  draft: {
    revision: '4',
    configurationDigest: digest,
    configuration: {
      name: 'OpenStreetMap · 地图查询',
      sourceType: 'remote_mcp',
      connection: {
        url: 'https://openstreetmap.caseyjhand.com/mcp',
        transport: 'streamable-http',
      },
      tools: [
        { name: 'openstreetmap_reverse_geocode', enabled: true },
        { name: 'openstreetmap_search_places', enabled: true },
      ],
    },
  },
  catalog: {
    hash: 'b'.repeat(64),
    configurationDigest: digest,
    tools: [
      {
        name: 'openstreetmap_reverse_geocode',
        title: 'Look up address details for OSM objects by ID',
        description: 'Reverse geocode latitude and longitude coordinates into a structured address.',
        inputSchema: {
          type: 'object',
          properties: {
            lat: { type: 'number', description: '纬度（-90 至 90）' },
            lon: { type: 'number', description: '经度（-180 至 180）' },
            zoom: { type: 'integer', default: 18, description: '细节层级' },
          },
          required: ['lat', 'lon'],
        },
      },
      {
        name: 'openstreetmap_search_places',
        title: 'Find OSM features inside a bounding box or near a point',
        description: 'Search OpenStreetMap places by query string or bounding box.',
        inputSchema: {
          type: 'object',
          properties: {
            query: { type: 'string', description: '搜索关键词' },
            limit: { type: 'integer', default: 5 },
          },
          required: ['query'],
        },
      },
      {
        name: 'openstreetmap_get_route',
        title: 'Calculate route between two geographic points',
        description: 'Compute driving, walking, or cycling route distance and steps.',
        inputSchema: { type: 'object', properties: { origin: { type: 'string' }, destination: { type: 'string' } }, required: ['origin', 'destination'] },
      },
      {
        name: 'openstreetmap_nearby_amenities',
        title: 'Find nearby amenities around coordinates',
        inputSchema: { type: 'object', properties: { lat: { type: 'number' }, lon: { type: 'number' } }, required: ['lat', 'lon'] },
      },
      {
        name: 'openstreetmap_polygon_lookup',
        title: 'Inspect administrative boundaries for a region',
        inputSchema: { type: 'object', properties: { name: { type: 'string' } }, required: ['name'] },
      },
      {
        name: 'openstreetmap_elevation',
        title: 'Get terrain elevation at coordinates',
        inputSchema: { type: 'object', properties: { lat: { type: 'number' }, lon: { type: 'number' } }, required: ['lat', 'lon'] },
      },
    ],
  },
  publication: { version: '2', publishedAt: '2026-12-23T09:42:40Z' },
  capabilities: {
    create: true,
    edit: true,
    discover: true,
    test: true,
    publish: true,
    saveExample: true,
    generateOutput: true,
    applyOutput: true,
  },
  limits: { maxTools: 32, maxMappings: 64, maxArgumentsBytes: 65536, maxExampleBytes: 65536 },
};

const historyItems = [
  {
    operationId: 'op-20261223-001',
    state: 'completed',
    tool: 'openstreetmap_reverse_geocode',
    configurationRevision: '4',
    configurationDigest: digest,
    catalogHash: 'b'.repeat(64),
    outdated: false,
    startedAt: '2026-12-23T09:42:40.000Z',
    completedAt: '2026-12-23T09:42:40.312Z',
    arguments: { lat: 39.9042, lon: 116.4074 },
    result: {
      isError: false,
      content: [{ type: 'text', text: '{"city":"北京市","country":"中国"}' }],
    },
  },
];

test('MCP 默认展示配置，独立调试保留参数，宽屏并列、窄屏上下滚动', async ({ page }) => {
  await uiFixture(page);
  const calls: unknown[] = [];
  await page.route('**/api/studio/mcp-**', async (route) => {
    const url = new URL(route.request().url());
    if (url.pathname === `/api/studio/mcp-workspaces/${id}`) {
      return route.fulfill({ json: mcpDetail });
    }
    if (url.pathname === `/api/studio/mcp-workspaces/${id}/test-calls`) {
      if (route.request().method() === 'POST') {
        calls.push(route.request().postDataJSON());
        return route.fulfill({ json: historyItems[0] });
      }
      return route.fulfill({ json: { items: historyItems, nextCursor: '' } });
    }
    if (url.pathname === '/api/studio/mcp-credentials') {
      return route.fulfill({ json: { items: [], limit: 100, truncated: false } });
    }
    if (url.pathname === '/api/studio/mcp-workspaces') {
      return route.fulfill({
        json: { items: [mcpDetail.workspace], page: 1, pageSize: 12, total: 1, capabilities: mcpDetail.capabilities },
      });
    }
    return route.fallback();
  });

  await page.setViewportSize({ width: 1440, height: 900 });
  await page.goto(`/mcp?resource=${id}`);

  const workspace = page.getByRole('region', { name: 'MCP 配置与调试' });
  const enter = workspace.getByRole('button', { name: '进入调试', exact: true });
  const back = workspace.getByRole('button', { name: '返回配置', exact: true });
  const address = workspace.getByLabel('MCP 服务地址', { exact: true });
  const debug = page.getByRole('region', { name: 'MCP 真实调试' });
  const request = debug.getByRole('region', { name: '调试请求' });
  const result = debug.getByRole('region', { name: '调试结果' });
  const send = page.getByRole('button', { name: '发送请求', exact: true });
  const lat = request.getByLabel('$.lat', { exact: true });
  const lon = request.getByLabel('$.lon', { exact: true });
  const zoom = request.getByLabel('$.zoom', { exact: true });

  async function expectNoOverflow() {
    await expect.poll(() => workspace.evaluate(element => {
      const nodes = [document.documentElement, element, ...element.querySelectorAll(
        'header, [aria-label="MCP 配置"], [aria-label="MCP 真实调试"], [aria-label="调试请求"], [aria-label="调试结果"]',
      )];
      return nodes.filter(node => {
        const box = node.getBoundingClientRect();
        return node.scrollWidth > node.clientWidth + 1 || box.left < -1 || box.right > window.innerWidth + 1;
      }).map(node => node.getAttribute('aria-label') ?? node.tagName);
    })).toEqual([]);
  }

  async function expectConfiguration() {
    await expect(address).toBeVisible();
    await expect(enter).toBeInViewport({ ratio: 1 });
    await expect(debug).toBeHidden();
    await expect(send).toBeHidden();
    await expectNoOverflow();
  }

  await expect(workspace).toBeVisible();
  await expect(workspace.locator('h1')).toHaveText(mcpDetail.workspace.name);
  await expectConfiguration();
  await expect(workspace.getByRole('button', { name: '发布', exact: true })).toBeInViewport({ ratio: 1 });
  await enter.click();
  await expect(address).toBeHidden();
  await expect(debug.getByLabel('当前调试工具', { exact: true })).toBeVisible();
  await expect(debug.getByText('包含', { exact: true })).toHaveCount(0);
  await expect(debug.getByRole('checkbox', { name: /包含/ })).toHaveCount(0);

  await send.click();
  await expect(lat).toHaveAttribute('aria-invalid', 'true');
  await expect(lon).toHaveAttribute('aria-invalid', 'true');
  expect(calls).toHaveLength(0);
  const shotDir = process.env.MCP_SHOT_DIR;
  if (shotDir) {
    await page.screenshot({ path: `${shotDir}/mcp-v2-invalid.png` });
  }

  await lat.fill('39.9042');
  await lon.fill('116.4074');
  await zoom.fill('15');
  await back.click();
  await expectConfiguration();
  await enter.click();
  await expect(lat).toHaveValue('39.9042');
  await expect(lon).toHaveValue('116.4074');
  await expect(zoom).toHaveValue('15');
  await send.click();
  const outcome = result.getByText('已返回', { exact: true });
  await expect(outcome).toBeVisible();
  expect(calls).toEqual([expect.objectContaining({
    tool: historyItems[0].tool, arguments: { lat: 39.9042, lon: 116.4074, zoom: 15 },
  })]);

  for (const viewport of [{ width: 1440, height: 900 }, { width: 1920, height: 1080 }, { width: 600, height: 600 }]) {
    await page.setViewportSize(viewport);
    await expectNoOverflow();
    await expect.poll(async () => {
      const [input, output] = await Promise.all([request.boundingBox(), result.boundingBox()]);
      if (!input || !output) return false;
      return viewport.width === 600
        ? input.y + input.height <= output.y + 1 && Math.abs(input.x - output.x) <= 1
        : input.x + input.width <= output.x + 1 && Math.abs(input.y - output.y) <= 1;
    }, `调试请求与结果布局 ${viewport.width}px`).toBe(true);
    if (shotDir) await page.screenshot({ path: `${shotDir}/mcp-detail-${viewport.width}.png` });
  }
  const canScroll = await result.evaluate(panel => {
    for (let node = panel.parentElement; node; node = node.parentElement) {
      if (/^(auto|scroll)$/.test(getComputedStyle(node).overflowY) && node.scrollHeight > node.clientHeight) return true;
    }
    return false;
  });
  expect(canScroll).toBe(true);
  await outcome.scrollIntoViewIfNeeded();
  await expect(outcome).toBeInViewport();
  await lat.scrollIntoViewIfNeeded();
  await expect(lat).toBeInViewport();
  await back.click();
  await expectConfiguration();
});
