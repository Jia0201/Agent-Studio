// @vitest-environment jsdom
import { act, createElement } from 'react';
import { createRoot } from 'react-dom/client';
import { renderToStaticMarkup } from 'react-dom/server';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { RuntimeEngineSelector } from '../components/RuntimeEngineSelector';
import {
  bindAgentRuntime,
  FALLBACK_RUNTIMES,
  fetchAgentRuntimes,
  isAgentScopeEngine,
  selectActiveAgentRuntime,
  type AgentRuntimesPayload,
} from '@/shared/api/runtimeApi';

const mockPayload: AgentRuntimesPayload = {
  ...FALLBACK_RUNTIMES,
  runtimes: FALLBACK_RUNTIMES.runtimes.map((item) => ({
    ...item,
    available: true,
    status: 'ready',
  })),
};

describe('RuntimeEngineSelector & runtimeApi', () => {
  afterEach(() => {
    vi.restoreAllMocks();
    vi.unstubAllGlobals();
    document.body.innerHTML = '';
  });

  it('原生底座徽标可聚焦，并只提示已确认的相应权限', async () => {
    vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT',true);
    vi.stubGlobal('fetch',vi.fn(async () => Response.json({...mockPayload,sessionIsolation:'execution'})));
    const host = document.createElement('div');
    document.body.appendChild(host);
    const root = createRoot(host);
    await act(async () => root.render(<RuntimeEngineSelector compact runner="managed"
      managedAccess={{files:true, python:false}}/>));
    const badge = host.querySelector<HTMLSpanElement>('.as-sandbox-badge')!;
    expect(badge.tabIndex).toBe(0);
    expect(badge.textContent).toBe('AgentScope 原生服务');
    await act(async () => badge.focus());
    const tip = document.querySelector('[role="tooltip"]');
    expect(tip?.textContent).toContain('可上传附件');
    expect(tip?.textContent).toContain('脚本执行尚未启用');
    await act(async () => root.unmount());
  });

  it('uses 2.0.5 for new AgentScope sessions and recognizes historical 2.0.4 runs', () => {
    expect(FALLBACK_RUNTIMES.runtimes.find(item => item.id === 'agentscope')).toMatchObject({
      version: '2.0.5',
      engineId: 'agentscope-service-java-2.0.5',
    });
    expect(isAgentScopeEngine('agentscope-service-java-2.0.4')).toBe(true);
    expect(isAgentScopeEngine('agentscope-service-java-2.0.5')).toBe(true);
    expect(isAgentScopeEngine('pi-agent-java-0.1.0')).toBe(false);
    expect(isAgentScopeEngine(undefined)).toBe(false);
  });

  it('renders AgentScope, Pi, and Google ADK coexistence selector in static markup', () => {
    const html = renderToStaticMarkup(createElement(RuntimeEngineSelector, { compact: false }));
    expect(html).toContain('AgentScope / Pi / Google ADK');
    expect(html).toContain('AgentScope Java');
    expect(FALLBACK_RUNTIMES.runtimes.map((item) => item.id)).toEqual([
      'agentscope',
      'pi',
      'google-adk',
    ]);
  });

  it('fetches coexisting runtimes and switches active runtime via API', async () => {
    const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      if (url.endsWith('/active') && init?.method === 'PUT') {
        const body = JSON.parse(String(init.body)) as {
          runtimeId: AgentRuntimesPayload['activeRuntime'];
        };
        return new Response(
          JSON.stringify({ ...mockPayload, activeRuntime: body.runtimeId }),
          { status: 200, headers: { 'Content-Type': 'application/json' } }
        );
      }
      if (url.includes('/bindings/agent-42') && init?.method === 'PUT') {
        const body = JSON.parse(String(init.body)) as {
          runtimeId: AgentRuntimesPayload['activeRuntime'];
        };
        return new Response(
          JSON.stringify({
            ...mockPayload,
            bindings: { 'agent-42': body.runtimeId },
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } }
        );
      }
      return new Response(JSON.stringify(mockPayload), {
        status: 200,
        headers: { 'Content-Type': 'application/json' },
      });
    });
    vi.stubGlobal('fetch', fetchMock);

    const listed = await fetchAgentRuntimes();
    expect(listed.connected).toBe(true);
    expect(listed.payload.runtimes.map((r) => r.id)).toEqual([
      'agentscope',
      'pi',
      'google-adk',
    ]);

    const switched = await selectActiveAgentRuntime('google-adk');
    expect(switched.activeRuntime).toBe('google-adk');

    const bound = await bindAgentRuntime('agent-42', 'pi');
    expect(bound.bindings['agent-42']).toBe('pi');
  });

  it('mounts compact selector cleanly in jsdom without errors', async () => {
    (globalThis as unknown as { IS_REACT_ACT_ENVIRONMENT?: boolean }).IS_REACT_ACT_ENVIRONMENT = true;
    vi.stubGlobal(
      'fetch',
      vi.fn(async () =>
        new Response(JSON.stringify(mockPayload), {
          status: 200,
          headers: { 'Content-Type': 'application/json' },
        })
      )
    );
    const container = document.createElement('div');
    document.body.appendChild(container);
    const root = createRoot(container);
    await act(async () => {
      root.render(createElement(RuntimeEngineSelector, { compact: true }));
    });
    expect(container.querySelector('[aria-label="执行底座"]')).not.toBeNull();
    await act(async () => {
      root.unmount();
    });
  });
});
