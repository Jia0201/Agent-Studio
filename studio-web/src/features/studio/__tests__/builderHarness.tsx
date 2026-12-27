// @vitest-environment jsdom
// Exercise the real composer, editor and API client against controlled HTTP responses.
import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { afterEach, beforeEach, vi } from 'vitest';
import { StudioHome } from '../StudioHome';
import {emptyDraft, type Command, type Session, type SessionIndex } from '../builder/session';

const id = '00000000-0000-4000-8000-000000000001';
const assistant = '00000000-0000-4000-8000-000000000002';
const target = '00000000-0000-4000-8000-000000000003';
const mcp = '00000000-0000-4000-8000-000000000004';
const path = '/api/agent-builder/sessions';
const models = [{id: assistant, name: '创建模型', model: 'A'}, {id: target, name: '业务模型', model: 'B'}];
const draft = {...emptyDraft(), name: '订单专员', deploymentId: target, systemPrompt: '保留发票原文'};
const at = '2026-12-26T07:00:00Z';
const session: Session = {
  id, revision: 1, mode: 'smart', builderDeploymentId: assistant, draft,
  turns: [{input:'需求', reply:'请提供业务范围', state:'answered', summary:[],
    environment:'execution',runner:'harness',records:[
      {step:'runtime',at,environment:'execution',runner:'harness'}, {step:'submitted',at},
      {step:'reply',at}, {step:'sandbox_closed',at}, {step:'validated',at},
    ]}],
};
type Write = {url: string; key: string; accept: string | null; prefer: string | null; body: Command & {
  revision: number; enqueue?: Extract<Command, {action:'start'|'message'}>;
}};
let writes: Write[];
let reads: string[];
let index: SessionIndex;
let root: Root;
let client: QueryClient;
let host: HTMLDivElement;
const onHref = vi.fn();
beforeEach(() => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} });
  window.history.replaceState(null, '', '/home');
  host = document.createElement('div');
  document.body.append(host);
  root = createRoot(host);
  client = new QueryClient({ defaultOptions: {queries: {retry: false, gcTime: 0}} });
  client.setQueryDefaults(['actor'], {gcTime: Infinity});
  client.setQueryData(['actor'], { userId: 'test-user', workspaceId: 'test-workspace' });
  index = { preference: 'step', models, defaultDeploymentId: assistant, items: [
    {id, mode: 'smart', name: draft.name, updatedAt: '2026-12-01T12:30:00Z', revision: 1},
  ]};
  onHref.mockReset();
  reads = [];
  writes = [];
});
afterEach(async () => {
  await act(async () => root.unmount());
  client.clear();
  host.remove();
  vi.useRealTimers();
  vi.unstubAllGlobals();
});
function serve(post: (request: Write) => Response|Promise<Response>, read = () => Response.json(session)) {
  vi.stubGlobal('fetch', async (input: string, init?: RequestInit) => {
    if (init?.method === 'POST') {
      const headers = new Headers(init.headers);
      const request = { url: input, accept:headers.get('Accept'), prefer:headers.get('Prefer'),
        key: headers.get('Idempotency-Key')!, body: JSON.parse(String(init.body)) };
      writes.push(request);
      return post(request);
    }
    reads.push(input);
    if (input === path || input.startsWith(path + '?')) return Response.json(index);
    if (input === '/api/agent-session-files') return Response.json({enabled:true,scriptFiles:true});
    if (input.startsWith(path + '/')) return read();
    if (input === '/api/knowledge-bases') return Response.json({
      items:[{id:'11111111-1111-4111-8111-111111111111',revision:'3',name:'售后政策',documentCount:2,canManage:false}],
      scripts:[],sandboxEnabled:false,
    });
    if (input === '/api/studio/a2ui/cards?publishedOnly=true') return Response.json({
      items:[{
        id:'22222222-2222-4222-8222-222222222222', revision:1, versionId:'v1', canEdit:true, status:'published',
        document:{name:'账户总览', category:'general', description:'展示账户余额', a2uiJsonl:''},
      }],
    });
    if (input === '/api/agent-resources') return Response.json({items: [
      {id:'orders', versionId:mcp, type:'mcp', name:'订单查询', currentRevision:1},
      {id:'shipping', versionId:'shipping-v2', type:'skill', name:'物流追踪', currentRevision:2},
      {id:'preference', versionId:'pref-v1', type:'memory', name:'客户偏好', currentRevision:1},
    ]});
    if (input === '/api/deployments') return Response.json(models.map(m => ({
      ...m, config: {model: m.model, capabilities: { operations: ['chat'] }},
    })));
    if (input.endsWith('section=totals')) return Response.json({cards:{total:0,published:0}, applications:{total:0,published:0,draft:0}});
    if (input.endsWith('section=activity')) return Response.json({recentRuns:[]});
    return Response.json({items:[]});
  });
}
async function flush(action?: () => void) {
  await act(async () => {
    action?.();
    if (vi.isFakeTimers()) await vi.advanceTimersByTimeAsync(15);
    else await new Promise(resolve => setTimeout(resolve, 15));
  });
}
async function renderHome(initialSession?: Session) {
  await flush(() => root.render(<QueryClientProvider client={client}>
    <StudioHome active onHref={onHref} onNavigate={() => {}} deployments={[]} initialSession={initialSession}/>
  </QueryClientProvider>));
  await flush();
}
async function reloadHome() {
  await flush(() => root.unmount());
  root = createRoot(host);
}
async function openSessionLink(sessionId: string) {
  window.history.replaceState(null, '', '/home?builder=' + sessionId);
  await renderHome();
}
async function mount(initialSession?: Session) {
  await renderHome(initialSession);
  vi.useFakeTimers({toFake:['setTimeout','clearTimeout']});
}
function advance(ms=1000) {
  return act(async () => {await vi.advanceTimersByTimeAsync(ms);});
}
function deferredEdit() {
  let resolve!: (r:Response) => void;
  const pending = new Promise<Response>(done => {resolve = done;});
  return {pending, resolve};
}
function button(name: string) {
  const node = [...document.querySelectorAll('button')].find(el =>
    el.getAttribute('aria-label') === name || el.textContent?.trim() === name);
  if (!node) throw Error('找不到按钮 ' + name + '，页面内容 ' + host.textContent);
  return node;
}
const click = (name: string) => flush(() => button(name).click());
function field(name: string) {
  const input = host.querySelector<HTMLInputElement | HTMLTextAreaElement>('[aria-label="' + name + '"]');
  if (!input) throw Error('找不到输入框 ' + name);
  return input;
}
function fill(name: string, value: string) {
  return flush(() => {
    const input = field(name);
    Object.getOwnPropertyDescriptor(Object.getPrototypeOf(input), 'value')!.set!.call(input, value);
    input.dispatchEvent(new Event('input', {bubbles:true}));
  });
}

export {
  id, assistant, target, mcp, path, models, draft, session, writes,
  reads, index, root, client, host, onHref, serve, flush, renderHome,
  openSessionLink, reloadHome, mount, advance, deferredEdit, button, click, field, fill,
};
