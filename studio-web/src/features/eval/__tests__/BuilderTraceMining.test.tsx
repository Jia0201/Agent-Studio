// @vitest-environment jsdom
import { act } from 'react';
import { createRoot } from 'react-dom/client';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { afterEach, expect, it, vi } from 'vitest';
import { EvalCenterWorkspace } from '../EvalCenterWorkspace';

const creator = 'studio-internal-builder-v2';
const trace = {
  trace_id: 'af'.repeat(16), agent_id: creator, status: 'ok', service_name: 'studio-agent-java',
  root_span_name: 'invoke_agent', input_preview: '如何查退货进度？', output_preview: '请选择订单。',
  run_id: 'test-run', session_id: 'test-session', reasoning_preview: 'must-not-export',
};
afterEach(() => { vi.unstubAllGlobals(); });

async function checkFlow(builder: boolean) {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  const writes: {url: string; body: Record<string, unknown>}[] = [];
  const reads: URLSearchParams[] = [];
  vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL, init: RequestInit = {}) => {
    const url = String(input);
    if (init.method === 'POST') {
      writes.push({url, body:JSON.parse(String(init.body))});
      return Response.json({id:'new-suite', name:'测试集', application_id:'order'});
    }
    if (url.includes('/observability/v1/traces')) {
      const params = new URL(url, 'http://localhost').searchParams;
      reads.push(params);
      if (params.get('offset') === '12') return Response.json({items:[{...trace, trace_id:'cc'.repeat(16)}], total:13});
      return params.get('agent_id')===creator
        ? Response.json({items:[trace, {...trace, trace_id:'bb'.repeat(16), output_preview:null}], total:13})
        : Response.json({items:[{...trace, agent_id:'order'}], total:1});
    }
    return Response.json({items:[]});
  }));
  const client = new QueryClient();
  client.setQueryData(['actor'], {tenantId:'tenant', workspaceId:'space', userId:'member', role:'member'});
  const host = document.createElement('div');
  document.body.append(host);
  const root = createRoot(host);
  const flush = async (action?: () => void) => {
    await act(async () => { action?.(); await new Promise(resolve => setTimeout(resolve, 10)); });
    await act(async () => { await new Promise(resolve => setTimeout(resolve, 10)); });
  };
  const click = (selector:string) => flush(() => document.querySelector<HTMLButtonElement>(selector)!.click());
  try {
    await flush(() => root.render(<QueryClientProvider client={client}>
      <EvalCenterWorkspace applicationId="order" onHref={vi.fn()}/>
    </QueryClientProvider>));
    await click('[data-action="mine"]');
    expect(reads.at(-1)?.get('agent_id')).toBe('order');
    if (builder) {
      await click('[aria-label="仅首页创建助手"]');
      expect(reads.at(-1)?.get('agent_id')).toBe(creator);
      expect(reads.at(-1)?.get('limit')).toBe('12');
      expect(document.querySelectorAll<HTMLInputElement>('.evalc-trace-pick-list .evalc-trace-pick-row input')[1].disabled).toBe(true);
      expect(document.body.textContent).toContain('未采集');
    }
    await click('.evalc-trace-pick-list .evalc-trace-pick-row input');
    if (builder) {
      await click('[aria-label="链路下一页"]');
      expect(reads.at(-1)?.get('offset')).toBe('12');
      expect(reads.at(-1)?.get('agent_id')).toBe(creator);
    }
    await click('.evalc-dialog footer button:last-child');
    expect(writes).toHaveLength(1);
    return writes[0];
  } finally {
    await act(async () => root.unmount());
    client.clear();
    host.remove();
  }
}

it('创建助手按空间和来源分页，只将选定的脱敏问答与来源写入当前目标的评测集', async () => {
  const result = await checkFlow(true);
  expect(result.url).toBe('/api/eval/v1/suites');
  expect(result.body).toMatchObject({application_id:'order', cases:[{
    source_trace_id:trace.trace_id, input:trace.input_preview, expected_text:trace.output_preview,
  }]});
  expect(JSON.stringify(result.body)).not.toMatch(/must-not-export|test-session|test-run/);
});

it('普通调用继续交给评测服务按 Trace ID 提取', async () => {
  const result = await checkFlow(false);
  expect(result.url).toBe('/api/eval/v1/datasets/from-traces');
  expect(result.body).toMatchObject({application_id:'order', trace_ids:[trace.trace_id]});
});
