import { expect, test } from '@playwright/test';
import { readFile } from 'node:fs/promises';
import { FALLBACK_RUNTIMES } from '../../src/shared/api/runtimeApi';
import { modelId, uiFixture } from './ui-fixtures';

const gateway = process.env.STUDIO_TEST_PYTHON_GATEWAY ?? '';
const applicationId = process.env.STUDIO_TEST_PYTHON_APP ?? '';
const versionId = process.env.STUDIO_TEST_PYTHON_VERSION ?? '';
const client = process.env.STUDIO_TEST_PYTHON_AUTH ?? '';
const uuid = /^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/i;

test.use({trace: 'off', video: 'off', screenshot: 'off', viewport: {width: 1440, height: 900}});
test.skip(!gateway || !applicationId || !versionId || !client, '需要隔离的 LocalPythonGatewayIT 实例');

test('隔离 Java 网关处理 CSV，预览和批准本轮脚本后下载生成文件', async ({page}) => {
  test.setTimeout(130_000);
  const port = /^http:\/\/127\.0\.0\.1:([1-9]\d{0,4})\/?$/.exec(gateway)?.[1];
  if (!port || Number(port) > 65535 || !uuid.test(applicationId) || !uuid.test(versionId))
    throw new Error('仅允许 127.0.0.1 隔离测试端口和 UUID 应用、版本标识');
  if (!/^[!-~]+$/.test(client)) throw new Error('无效的测试客户端标识');

  // Only the signed-in workbench, editor metadata and runtime advertisement use fixtures.
  await uiFixture(page);
  const app = '/api/agent-applications/' + applicationId;
  const name = '数据分析助手';
  const updatedAt = new Date().toISOString();
  await page.route('**/agent-runtime/**', route => route.fulfill({
    json: {...FALLBACK_RUNTIMES, sessionIsolation: 'required', pythonAnalysis: true},
  }));
  await page.route('**/api/**', async route => {
    const request = route.request();
    const {pathname, search} = new URL(request.url());
    const method = request.method();
    if (method === 'GET' && pathname === app) return route.fulfill({json: {
      application: {id: applicationId, name, goal: '汇总 CSV 数据', source: 'platform', kind: 'single',
        status: 'pending_publish', currentDraftRevision: 1, memberCount: 1, updatedAt},
      draft: {id: 'draft', applicationId, revision: 1, updatedAt, definition: {
        kind: 'single', templateKey: 'single', members: [{key: 'main', name, role: 'main',
          systemPrompt: '仅按需分析数据。', deploymentId: modelId, skillVersionIds: [], mcpConnectionIds: []}],
      }},
    }});
    if (method === 'POST' && pathname === app + '/compile')
      return route.fulfill({json: {versionId, sourceDraftRevision: 1}});

    const read = method === 'GET' && (pathname === app + '/runs' ||
      /^\/api\/agent-(python|session-files)(\/|$)/.test(pathname));
    const run = (method === 'GET' || method === 'POST') && /^\/api\/agent-runs(\/|$)/.test(pathname);
    if (!read && !run) return route.fallback();

    // Keep test credentials in Node, never in browser requests, forwarded redirects or traces.
    const headers: Record<string, string> = {'X-Test-Client': client};
    if (method === 'POST') {
      headers['Content-Type'] = 'application/json';
      const key = request.headers()['idempotency-key'];
      if (key) headers['Idempotency-Key'] = key;
    }
    const response = await fetch('http://127.0.0.1:' + port + pathname + search, {
      method, headers, redirect: 'error', body: request.postData() ?? undefined,
      signal: AbortSignal.timeout(60_000),
    });
    const disposition = response.headers.get('content-disposition');
    const cache = response.headers.get('cache-control');
    return route.fulfill({
      status: response.status,
      contentType: response.headers.get('content-type') ?? 'application/json',
      headers: {
        ...(disposition && {'Content-Disposition': disposition}),
        ...(cache && {'Cache-Control': cache}),
      },
      body: Buffer.from(await response.arrayBuffer()),
    });
  });

  await page.goto('/agents/debug?application=' + applicationId);
  await page.getByRole('button', {name: '权限策略', exact: true}).click();
  await page.getByRole('dialog', {name: '选择权限策略'}).getByRole('button', {name: '每次确认'}).click();
  await page.getByLabel('选择本轮附件').setInputFiles({
    name: 'rows.csv', mimeType: 'text/csv', buffer: Buffer.from('2,3'),
  });
  await expect(page.getByRole('button', {name: '移除附件 rows.csv'})).toBeEnabled();
  const input = '请计算附件中两个数的和，将结果保存为 sum.txt。';
  await page.getByLabel('给 Agent 发送消息').fill(input);
  const submitted = page.waitForResponse(r =>
    r.request().method() === 'POST' && new URL(r.url()).pathname === '/api/agent-runs', {timeout: 60_000});
  await page.getByRole('button', {name: '发送消息', exact: true}).click();
  const response = await submitted;
  expect(response.status()).toBe(202);
  expect(response.request().postDataJSON()).toMatchObject({
    applicationVersionId: versionId, scriptMode: 'confirm', input,
    attachments: [{name: 'rows.csv', contentBase64: 'Miwz'}],
  });

  const approval = page.getByRole('article', {name: 'studio_python'});
  await approval.getByRole('button', {name: '查看脚本'}).click({timeout: 60_000});
  const source = approval.getByLabel('待审批脚本');
  await expect(source).toBeVisible({timeout: 15_000});
  const code = await source.innerText();
  expect(code.includes('STUDIO_ATTACHMENTS') && code.includes("save_artifact('sum.txt'")).toBe(true);
  await page.screenshot({path: 'output/runs/agent-python-ui/real-approval.png', animations: 'disabled'});
  await approval.getByRole('button', {name: '同意本次调用'}).click();
  await expect(page.getByText('合计为 5，结果已保存到 sum.txt。', {exact: true}).first()).toBeVisible({timeout: 60_000});
  const file = page.getByRole('button', {name: '下载生成文件 sum.txt', exact: true});
  await expect(file).toBeVisible({timeout: 15_000});
  await file.scrollIntoViewIfNeeded();
  await page.screenshot({path: 'output/runs/agent-python-ui/real-result.png', animations: 'disabled'});
  const download = page.waitForEvent('download', {timeout: 15_000});
  await file.click();
  const artifact = await download;
  expect(artifact.suggestedFilename()).toBe('sum.txt');
  expect(await readFile(await artifact.path(), 'utf8')).toBe('5');
});
