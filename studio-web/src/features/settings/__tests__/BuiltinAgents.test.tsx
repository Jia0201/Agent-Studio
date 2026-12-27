// @vitest-environment jsdom
import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { BuiltinAgents } from '../BuiltinAgents';

const revision = 'a7b3c'.repeat(8);
const base = 'https://github.com/example/skills/tree/' + revision + '/skills/';
const skill = {
  id: 'skill-author', name: '创建规范', description: '编写适用场景', instructions: '# 编写规范\n<img src="test">',
  files: ['SKILL.md', 'references/examples.md'], sourceUrl: base + 'skill-author', revision, license: 'Apache-2.0',
};
let client: QueryClient;
let host: HTMLDivElement;
let root: Root;

beforeEach(() => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  client = new QueryClient();
  host = document.createElement('div');
  document.body.append(host);
  root = createRoot(host);
});

afterEach(async () => {
  await act(async () => root.unmount());
  client.clear();
  host.remove();
  vi.unstubAllGlobals();
});

async function mount(skills: Partial<typeof skill>[]) {
  const defaults = {engine: 'AgentScope', version: '1.0', systemPrompt: '助手提示词', tools: []};
  const fetch = vi.fn(async () => Response.json({
    models: [], activity: [], sandboxMode: 'execution',
    agents: [
      {...defaults, id: 'agent-builder', name: '首页助手', skills: [{...skill, name: '首页规范', id: 'home'}]},
      {...defaults, id: 'skill-builder', name: 'Skill 创建助手', skills},
      {...defaults, id: 'a2ui-builder', name: '卡片设计助手', skills: [
        {...skill, id: 'card-h5-adapt', name: 'H5 窄屏与触控适配', instructions: '检查长文本和触控操作'},
      ]},
    ],
  }));
  vi.stubGlobal('fetch', fetch);
  await act(async () => root.render(<QueryClientProvider client={client}><BuiltinAgents/></QueryClientProvider>));
  await act(async () => { await new Promise(resolve => setTimeout(resolve, 0)); });
  expect(fetch).toHaveBeenCalledOnce();
  expect(fetch).toHaveBeenCalledWith('/api/agent-builder/builtin', expect.objectContaining({cache: 'no-store'}));
  return host.querySelector('article[aria-label="Skill 创建助手"]')!;
}

it('卡片设计助手单独展示挂载的技能和规范，不重复显示或混入其他助手的技能', async () => {
  await mount([skill]);
  const card = host.querySelector('article[aria-label="卡片设计助手"]')!;
  const rows = card.querySelectorAll<HTMLDetailsElement>('.builtin-mounted > details');
  expect(rows).toHaveLength(1);
  expect(rows[0].querySelector('summary')?.textContent).toContain('H5 窄屏与触控适配 (card-h5-adapt)');
  await act(async () => rows[0].querySelector('summary')!.click());
  expect(rows[0].querySelector('pre')?.textContent).toBe('检查长文本和触控操作');
  expect(card.textContent).not.toContain('skill-author');
  expect(card.querySelector('.builtin-mode')).toBeNull();
});

it('在卡片直接列出挂载名称和上游 ID，按需查看只读规范、许可、文件与固定来源', async () => {
  const other = {...skill, id: 'skill-review', name: '评审规范', sourceUrl: base + '.curated/skill-review', license: 'MIT'};
  const card = await mount([skill, other]);
  const rows = card.querySelectorAll<HTMLDetailsElement>('.builtin-mounted > details');
  expect(rows).toHaveLength(2);
  for (const [index, item] of [skill, other].entries()) {
    const row = rows[index];
    const heading = row.querySelector('summary')!;
    expect(row.parentElement?.closest('details')).toBeNull();
    expect(row.open).toBe(false);
    expect(heading.textContent).toContain(item.name + ' (' + item.id + ')');
    await act(async () => heading.click());
    expect(row.open).toBe(true);
    expect(row.querySelector('a')?.href).toBe(item.sourceUrl);
    expect(row.querySelector('a')?.rel).toContain('noreferrer');
    expect(row.textContent).toContain(item.license);
    expect(row.textContent).toContain(item.revision);
    expect([...row.querySelectorAll('.builtin-files code')].map(el => el.textContent)).toEqual(item.files);
    expect(row.querySelector('pre')?.textContent).toBe(item.instructions);
  }
  expect(host.querySelector('img,script,input,textarea,select,button')).toBeNull();
  const home = host.querySelector('article[aria-label="首页助手"]')!;
  expect(home.textContent).toContain('首页规范');
  expect(home.querySelector('.builtin-mounted summary')?.textContent).toContain('首页规范 (home)');
  expect(home.textContent).not.toContain('skill-review');
});

it('拒绝非 GitHub、非 HTTPS、目录逃逸及版本不一致的链接，兼容无上游信息的内置规范', async () => {
  const rejected = [
    'javascript:alert(1)', base.replace('https:', 'http:') + 'skill',
    base.replace('github.com', 'github.com.example.org') + 'skill',
    base.replace('github.com', 'github.com@example.org') + 'skill',
    base.replace(revision, 'b'.repeat(40)) + 'skill', base + '../skill', base + 'skill?redirect=other',
  ];
  const card = await mount([
    ...rejected.map((sourceUrl, i) => ({...skill, id: 'source-' + i, sourceUrl})),
    {...skill, id: 'legacy', sourceUrl: undefined, license: undefined, revision: undefined},
  ]);
  expect(card.querySelector('a')).toBeNull();
  expect(card.textContent?.match(/无法验证来源/g)).toHaveLength(rejected.length);
  expect(card.querySelector('.builtin-mounted details:last-child pre')?.textContent).toBe(skill.instructions);
});

it('未挂载时不虚构内置 Skill', async () => {
  const card = await mount([]);
  expect(card.querySelector('.builtin-mounted')).toBeNull();
  expect(card.textContent).not.toContain('已挂载内置 Skills');
});

it('运行详情只在点击时读取所选操作，不展示其他轮次、模型或会话设置', async () => {
  const sessionId = '00000000-0000-4000-8000-000000000001';
  const item = {sessionId, action:'message', createdAt:'2026-12-26T01:02:03Z', status:'succeeded'};
  const marker = crypto.randomUUID();
  const http = vi.fn<typeof fetch>().mockResolvedValueOnce(Response.json({
    models:[{name:'无关模型',id:'other',model:'test'}], defaultDeploymentId:'other', sandboxMode:'execution',
    activity:[item], agents:[{id:'agent-builder', name:'创建助手', engine:'不展示的底座', version:'1.3',
      systemPrompt:'生成配置', tools:[], skills:[]}],
  })).mockResolvedValueOnce(Response.json({...item, result:'pending', finishedAt:'2026-12-26T01:02:06Z',
    steps:[{step:'validated', at:'2026-12-26T01:02:05Z'}], draft:marker}));
  vi.stubGlobal('fetch', http);
  client.setQueryData(['actor'], {userId:'demo', workspaceId:'example'});
  await act(async () => root.render(<QueryClientProvider client={client}><BuiltinAgents/></QueryClientProvider>));
  await act(async () => {await new Promise(resolve => setTimeout(resolve, 25));});
  expect(host.textContent).not.toMatch(/无关模型|会话权限|沙箱范围|不展示的底座|当前空间可用/);
  expect(http).toHaveBeenCalledOnce();
  await act(async () => host.querySelector<HTMLButtonElement>('.builtin-activity button')!.click());
  await act(async () => {await new Promise(resolve => setTimeout(resolve, 25));});
  expect(http.mock.calls[1][0]).toBe('/api/agent-builder/builtin/activity/' + sessionId +
    '?action=message&createdAt=2026-12-26T01%3A02%3A03Z');
  const dialog = document.querySelector('[role=dialog]')!;
  expect(dialog.textContent).toContain('已校验配置建议');
  expect(dialog.textContent).toContain('等待确认');
  expect(JSON.stringify(client.getQueriesData({queryKey:['agent-builder']})).includes(marker)).toBe(false);
  await act(async () => dialog.querySelector<HTMLButtonElement>('button')!.click());
  expect(document.querySelector('[role=dialog]')).toBeNull();
});

it('某个助手挂载不可用时，隐藏该助手的残缺提示词与工具，保留其余助手', async () => {
  const http = vi.fn(async () => Response.json({activity: [], agents: [
    {id: 'skill-builder', name: 'Skill 创建助手', skillStatus: 'unavailable', tools: ['残缺工具'], systemPrompt: '残缺配置'},
    {id: 'evaluation', name: '评测助手', tools: [], systemPrompt: '评测规则'},
  ]}));
  vi.stubGlobal('fetch', http);
  await act(async () => root.render(<QueryClientProvider client={client}><BuiltinAgents/></QueryClientProvider>));
  await act(async () => {await new Promise(resolve => setTimeout(resolve, 25));});
  const card = host.querySelector('article[aria-label="Skill 创建助手"]')!;
  expect(card.textContent).toContain('挂载不可用');
  expect(card.textContent).not.toMatch(/残缺工具|残缺配置|系统提示词与工具/);
  expect(host.textContent).toContain('评测规则');
  expect(JSON.stringify(client.getQueriesData({queryKey:['agent-builder']})).includes('残缺')).toBe(false);
});
