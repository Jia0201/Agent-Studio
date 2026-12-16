import { createElement } from 'react';
import { renderToStaticMarkup } from 'react-dom/server';
import { describe, expect, it } from 'vitest';
import { AgentConversationWorkspace } from '@/features/agents/components/ConversationWorkspace';
import { AgentDataState, AgentStatusBadge } from '@/features/agents/components/AgentState';
import { AgentStudioFeature } from '@/features/agents/AgentStudioFeature';
import { AgentStudioRoute } from '@/features/agents/AgentStudioRoute';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { agentPageStateMatrix, runStatusPresentation } from '@/features/agents/lib/stateMatrix';

describe('Agent Studio R2 隔离组件', () => {
  it('状态矩阵覆盖全部首批视图且取消请求不是终态', () => {
    expect(Object.keys(agentPageStateMatrix)).toHaveLength(16);
    expect(runStatusPresentation.cancel_requested.terminal).toBe(false);
    expect(runStatusPresentation.unknown.label).toBe('结果未知');
  });

  it('应用工作区不再生成重复的底部标签栏', () => {
    const html = renderToStaticMarkup(createElement(AgentStudioFeature, { view: 'orchestration', applicationName: '合同应用', children: createElement('div', null, '内容') }));
    expect(html).toContain('合同应用');
    expect(html).not.toContain('as-tabs');
    expect(html).not.toContain('测试对比');
    expect(html).not.toContain('版本与部署');
    expect(html).not.toContain('推进演示事件');
  });

  it('手机预览沿用传入的 Session 与 Run，不在组件内创建假运行', () => {
    const html = renderToStaticMarkup(createElement(AgentConversationWorkspace, {
      state: 'ready', messages: [], run: { id: 'run-1', sessionId: 'session-1', applicationVersionId: 'version-1', status: 'running', input:'测试',result:null,errorCode:null,safeMessage:null,lastSequence:'0',createdAt:'2026-09-22T00:00:00Z' }, sessionId: 'session-1', mode: 'mobile', draft: '', onModeChange: () => undefined, onDraftChange: () => undefined, onSend: () => undefined,
    }));
    expect(html).toContain('session-1');
    expect(html).toContain('run-1');
    expect(html).toContain('运行中');
    expect(html).not.toContain('模拟');
  });

  it('错误状态直接可见并使用警报语义', () => {
    const html = renderToStaticMarkup(createElement(AgentDataState, { state: 'error', title: '加载失败', description: '脱敏错误' }));
    expect(html).toContain('role="alert"');
    expect(html).toContain('脱敏错误');
  });

  it('运行状态标签区分取消中与已取消', () => {
    expect(renderToStaticMarkup(createElement(AgentStatusBadge, { status: 'cancel_requested' }))).toContain('取消中');
    expect(renderToStaticMarkup(createElement(AgentStatusBadge, { status: 'cancelled' }))).toContain('已取消');
  });

  it('正式 Agent 路由先读取数据，不把未加载伪装成真实空态', () => {
    const html = renderToStaticMarkup(createElement(QueryClientProvider, { client:new QueryClient(),children:createElement(AgentStudioRoute, { sidebarOpen: true, openSidebar: () => undefined }) }));
    expect(html).not.toContain('开始你的第一个业务 POC');
    expect(html).toContain('as-skeleton');
    expect(html).toContain('创建应用');
    expect(html).not.toContain('class="as-header"');
    expect(html).not.toContain('Agent 应用');
    expect(html).not.toContain('Agent Studio 将在后续版本开放');
    expect(html).not.toContain('推进演示事件');
  });
});
