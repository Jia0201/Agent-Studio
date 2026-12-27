// @vitest-environment jsdom
import { afterEach, describe, expect, it, vi } from 'vitest';
import { renderToStaticMarkup } from 'react-dom/server';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { StudioSettings } from '@/features/settings/StudioSettings';
import { StudioHome } from '../StudioHome';
import { api } from '@/shared/api/client';
import { propose, resolveTurn, startSession } from '../../../../tests/builder-preview/fixture';

vi.mock('@/shared/api/client', async importOriginal => ({
  ...await importOriginal<typeof import('@/shared/api/client')>(), api: vi.fn(),
}));
const mockApi = vi.mocked(api);
const tool = { id:'tool', versionId:'v1', type:'mcp' as const, currentRevision:1, name:'订单查询' };
afterEach(() => { localStorage.clear(); mockApi.mockReset(); });

describe('首页对话创建的独立示例预览', () => {
  it('确认、拒绝、撤销均保留手工内容，未确认前不写入草稿', () => {
    const a = startSession('step','客服');
    const b = resolveTurn(a, 'applied');
    b.draft.systemPrompt = '手工内容';
    const c = propose(b, '简短回答');
    expect(c.draft.systemPrompt).toBe('手工内容');
    expect(resolveTurn(c,'rejected').draft).toEqual(b.draft);
    const d = resolveTurn(c, 'applied');
    expect(d.draft.systemPrompt).toContain('手工内容');
    expect(d.draft.systemPrompt).toContain('简短回答');
    expect(resolveTurn(d,'undone').draft).toEqual(b.draft);
  });
  it('智能确认对 MCP 请求等待确认，自动修改仅影响本地草稿', () => {
    const smart = propose(startSession('smart','客服'),'关联订单查询',[tool]);
    expect(smart.pending?.mcpConnectionIds).toEqual(['v1']);
    expect(smart.draft.mcpConnectionIds).toEqual([]);
    expect(resolveTurn(smart,'applied').draft.mcpConnectionIds).toEqual(['v1']);
    const auto = startSession('auto','客服');
    expect(propose(auto,'关联订单查询',[tool]).draft.mcpConnectionIds).toEqual(['v1']);
    expect(propose(auto,'不要关联订单查询',[tool]).draft.mcpConnectionIds).toEqual([]);
    expect(propose(auto,'关联订单查询助手',[tool]).draft.mcpConnectionIds).toEqual([]);
    expect(mockApi).not.toHaveBeenCalled();
  });
  it('只按明确指令切换执行策略，保留确认、拒绝和撤销', () => {
    const initial = startSession('smart', '创建一个研发项目组，使用计划执行和 AI Teams，动态调整计划，共享进度并互审');
    expect(initial.draft.execution).toMatchObject({
      mode: 'plan', replan: true, collaboration: 'teams', shareProgress: true, review: true,
    });
    expect(initial.draft.name).toBe('研发项目组');
    expect(initial.draft.systemPrompt).not.toContain('AI Teams');
    const pending = propose({ ...initial, mode: 'step' }, '切换到自主执行，改为单智能体');
    expect(pending.pending?.execution).toMatchObject({ mode: 'react', replan: false, collaboration: 'single' });
    expect(resolveTurn(pending, 'rejected').draft).toEqual(initial.draft);
    const next = resolveTurn(pending, 'applied');
    expect(next.draft.systemPrompt).toBe(initial.draft.systemPrompt);
    expect(resolveTurn(next, 'undone').draft).toEqual(initial.draft);
    expect(propose(initial, '关闭动态调整计划，关闭互审').draft.execution).toMatchObject({
      mode: 'plan', replan: false, review: false, collaboration: 'teams',
    });
    expect(mockApi).not.toHaveBeenCalled();
  });
  it('业务描述与资源名称中出现计划或团队字样时不切换策略', () => {
    const s = startSession('smart', '创建一个帮助团队制定营销计划的 Agent');
    const next = propose(s, '分析计划执行效果，不要开启动态调整计划');
    expect(next.draft.execution).toEqual(s.draft.execution);
    expect(next.draft.systemPrompt).toContain('分析计划执行效果');
    const namedResources = propose(s, '绑定订单查询、AI Teams', [tool, { ...tool, name: 'AI Teams', versionId: 'v2' }]);
    expect(namedResources.pending?.mcpConnectionIds).toEqual(['v1','v2']);
    expect(namedResources.pending?.execution).toBeUndefined();
  });
  it('首页草稿确认和任务执行独立显示，预览模式下没有保存按钮', () => {
    function render(input: string, previewOnly = false) {
      return renderToStaticMarkup(<QueryClientProvider client={new QueryClient()}>
        <StudioHome previewOnly={previewOnly} active={false} onNavigate={() => {}} onHref={() => {}} deployments={[]}
          initialSession={startSession('smart', input)}/>
      </QueryClientProvider>);
    }
    const basic = render('创建一个客服');
    expect(basic).toContain('保存 Agent');
    expect(basic).toContain('草稿修改方式，智能确认');
    expect(basic).toContain('任务执行');
    expect(basic).not.toContain('最大计划步骤');
    const active = render('创建一个客服，计划执行，AI Teams');
    expect(active).toContain('保存 Agent');
    expect(active).not.toContain('执行策略仅预览');
    const preview = render('创建一个客服，计划执行，AI Teams', true);
    expect(preview).toContain('预览配置');
    expect(preview).toContain('执行策略仅预览');
    expect(preview).toContain('最大计划步骤');
    expect(preview).toContain('添加成员');
    expect(preview).not.toContain('保存 Agent');
    expect(mockApi).not.toHaveBeenCalled();
  });
  it('仅平台管理员可查看内置助手，页面没有修改入口', () => {
    history.replaceState(null,'','/settings?tab=builtin-agents');
    const render = (platformAdmin:boolean) => {
      const client = new QueryClient();
      client.setQueryData(['studio-contexts', 'admin', 'workspace'], {platformAdmin, currentWorkspaceId:'workspace'});
      client.setQueryData(['actor'], {userId:'admin', workspaceId:'workspace'});
      client.setQueryData(['agent-builder', 'builtin', 'admin', 'workspace'], {
        agents: [{id:'agent-builder', name:'创建助手', systemPrompt:'系统角色说明', tools:['更新草稿']}],
        activity: [{sessionId:'session', action:'save', status:'succeeded', createdAt:'2026-12-14T00:00:00Z'}],
        models: [{id:'1',name:'助手模型',model:'test'}], defaultDeploymentId:'1',
      });
      return renderToStaticMarkup(<QueryClientProvider client={client}>
        <StudioSettings/>
      </QueryClientProvider>);
    };
    expect(render(false)).not.toContain('内置智能体');
    const html = render(true);
    expect(html).toContain('Agent Builder');
    expect(html).toContain('仅查看');
    expect(html).not.toMatch(/Engine A|助手模型|会话权限|沙箱范围/);
    for (const item of ['系统角色说明', '更新草稿', '会话 session']) expect(html).toContain(item);
    expect(html).not.toMatch(/<input|<textarea|<select|删除智能体|编辑配置/);  });
});
