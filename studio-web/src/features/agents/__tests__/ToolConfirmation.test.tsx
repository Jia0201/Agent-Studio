import { renderToStaticMarkup } from 'react-dom/server';
import { describe, expect, it } from 'vitest';
import type { AgentRunView, ToolConfirmationView } from '@agent-studio/contracts/legacy/agent/executions';
import { pendingToolTickets, type ToolReview } from '../hooks/useToolConfirmations';
import { eventLabels, ExecutionEvidence } from '../components/ExecutionEvidence';
import { AgentConversationWorkspace } from '../components/ConversationWorkspace';

const ticket: ToolConfirmationView = {
  id:'550e8400-e29b-41d4-a716-446655440001', toolName:'lookup_order', canDecide:true, expiresAt:'2099-01-01T00:00:00Z',
};
const run: AgentRunView = {
  id:'run', sessionId:'session', applicationVersionId:'version', input:'查询', status:'waiting_tool_confirmation',
  createdAt:'2026-12-13T17:12:00Z', lastSequence:'7', result:null, errorCode:null, safeMessage:null,
  toolConfirmations:[ticket],
};
const noop=()=>{};
const review: ToolReview = {runId:run.id,sessionId:run.sessionId,refresh:noop,decide:noop,items:[{ticket,expired:false}]};
const render=(override: Partial<ToolReview>={},current=run)=>renderToStaticMarkup(
  <AgentConversationWorkspace run={current} state="ready" messages={[]} mode="web" draft="输入"
    onSend={noop} onModeChange={noop} onDraftChange={noop} onRefresh={noop} sessionId={run.sessionId}
    toolReview={{...review,...override}}/>,
);

describe('工作台工具确认',()=>{
  it('正常对话和执行证据不展示手动刷新，错误和过期确认保留恢复操作', () => {
    expect(render()).not.toContain('刷新运行状态');
    expect(render({ items: [{ ticket, expired: true }] })).toContain('刷新确认状态');
    const evidence = (error?: string) => renderToStaticMarkup(
      <ExecutionEvidence mode="context" events={[]} runs={[run]} run={run} loading={false}
        error={error} onSelectRun={noop} onRefresh={noop} onContext={noop} />
    );
    const markup = evidence();
    expect(markup).not.toContain('刷新');
    expect(markup.indexOf('上下文视图')).toBeLessThan(markup.indexOf('独立 Debug'));
    expect(evidence('读取失败')).toContain('重新读取');
  });
  it('展示已记录的确认事件，不把用户决定误写成工具执行成功',()=>{
    expect(eventLabels['session.requires_action']).toBe('工具请求确认');
    expect(eventLabels['session.status_requires_action']).toBe('等待工具确认');
    expect(eventLabels['user.tool_confirmation']).toBe('已收到确认决定');
  });
  it('只使用唯一且有效的服务端待确认项',()=>{
    expect(pendingToolTickets(run)).toEqual([ticket]);
    for (const tickets of [undefined, [ticket,ticket], [{...ticket,id:'../other'}], [{...ticket,expiresAt:'not-a-time'}],
        [{...ticket,toolName:'  '}], [{...ticket,inputSha256:'not-a-digest'}]]) {
      expect(pendingToolTickets({...run,toolConfirmations:tickets})).toEqual([]);
    }
    expect(pendingToolTickets({...run,status:'cancel_requested'})).toEqual([]);
  });
  it('当前会话和运行必须同时匹配，终态不再显示确认单',()=>{
    const html=render();
    expect(html).toContain('lookup_order');
    expect(html).toContain('审批单到期');
    expect(html).toContain('本次运行提前结束时，审批单随即失效。');
    expect(html).toContain('同意本次调用');
    expect(html).toContain('拒绝');
    for (const other of [render({runId:'other'}),render({sessionId:'other'}),render({}, {...run,sessionId:'other'}),
        render({}, {...run,status:'cancelled'}),render({}, {...run,status:'unknown'})]) {
      expect(other).not.toContain('lookup_order');
      expect(other).not.toContain('同意本次调用');
    }
  });
  it('确认结果未知、已过期、无权限和已受理均不允许重复操作',()=>{
    for (const item of [{ticket,expired:true},{ticket:{...ticket,canDecide:false},expired:false},
        ...(['unknown','sending','accepted','conflict','denied'] as const).map(outcome=>({ticket,expired:false,outcome}))]) {
      const html=render({items:[item]});
      expect(html).not.toContain('同意本次调用');
      expect(html).not.toContain('>拒绝</button>');
    }
  });
});
