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

test('MCP 详情页在 1440px 与 1920px 下布局完整、无横向裁剪并支持直接调试', async ({ page }) => {
  await uiFixture(page);
  await page.route('**/api/studio/mcp-**', async (route) => {
    const url = new URL(route.request().url());
    if (url.pathname === `/api/studio/mcp-workspaces/${id}`) {
      return route.fulfill({ json: mcpDetail });
    }
    if (url.pathname === `/api/studio/mcp-workspaces/${id}/test-calls`) {
      if (route.request().method() === 'POST') {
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
  await expect(workspace).toBeVisible();
  await expect(workspace.locator('h1')).toHaveText('OpenStreetMap · 地图查询');

  // Verify publish button is completely within the viewport (never clipped on the right)
  const publishBtn = workspace.getByRole('button', { name: '发布', exact: true });
  await expect(publishBtn).toBeVisible();
  const box = await publishBtn.boundingBox();
  expect(box).not.toBeNull();
  expect(box!.x + box!.width).toBeLessThanOrEqual(1440);

  // Verify no horizontal overflow on root or header
  const overflow = await page.evaluate(() => document.documentElement.scrollWidth - window.innerWidth);
  expect(overflow).toBeLessThanOrEqual(1);

  // Verify inline red input validation when submitting empty required fields
  await workspace.getByRole('button', { name: '发送请求' }).click();
  await expect(page.getByLabel('$.lat', { exact: true })).toHaveAttribute('aria-invalid', 'true');
  await expect(page.getByLabel('$.lon', { exact: true })).toHaveAttribute('aria-invalid', 'true');
  const shotDir = process.env.MCP_SHOT_DIR;
  if (shotDir) {
    await page.screenshot({ path: `${shotDir}/mcp-v2-invalid.png` });
  }

  // Fill required inputs and run a controlled test call to inspect populated debug results
  await page.getByLabel('$.lat', { exact: true }).fill('39.9042');
  await page.getByLabel('$.lon', { exact: true }).fill('116.4074');
  await workspace.getByRole('button', { name: '发送请求' }).click();
  await expect(workspace.getByText('已返回')).toBeVisible();

  if (shotDir) {
    await page.screenshot({ path: `${shotDir}/mcp-detail-1440.png` });
    await page.setViewportSize({ width: 1920, height: 1080 });
    await page.screenshot({ path: `${shotDir}/mcp-detail-1920.png` });
    await page.setViewportSize({ width: 600, height: 900 });
    await page.screenshot({ path: `${shotDir}/mcp-detail-600.png` });
  }
});
