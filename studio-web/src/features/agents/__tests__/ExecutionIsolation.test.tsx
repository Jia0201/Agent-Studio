import { renderToStaticMarkup } from 'react-dom/server';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { controlledSessionMode, gatewaySessionMatches, type SessionIsolationMode } from '@agent-studio/contracts/legacy/agent/sandbox';
import { closeAgentSandboxSession, FALLBACK_RUNTIMES, isolationPolicy } from '@/shared/api/runtimeApi';
import { checkedReceipt } from '@/features/studio/builder/replyStream';
import { emptyDraft, type Session } from '@/features/studio/builder/session';
import { DebugInspectorPanel } from '../components/DebugInspectorPanel';

const noop = () => {};
const summary = (isolation?: SessionIsolationMode) => renderToStaticMarkup(
  <DebugInspectorPanel runs={[]} events={[]} sessionId="platform-id" revision={1} dirty={false}
    runtime="agentscope" isolation={isolation} submissionUnknown={false} submitting={false}
    onSelectRun={noop} onReconcile={noop} onCloseSandbox={noop} onNavigate={noop}/>
);

describe('平台隔离策略与实际回执', () => {
  afterEach(() => { vi.unstubAllGlobals(); });
  it('目录缺失或无效时既不推断默认策略也不显示会话回收', () => {
    expect(isolationPolicy(FALLBACK_RUNTIMES)).toBeUndefined();
    expect(isolationPolicy({...FALLBACK_RUNTIMES, sessionIsolation:'invalid' as SessionIsolationMode})).toBeUndefined();
    expect(summary()).toContain('策略未确认');
    expect(summary()).not.toContain('关闭');
    expect(summary('off')).toContain('原生服务');
    expect(summary('off')).not.toContain('关闭');
  });
  it.each(['execution','required'] as const)('区分 %s 会话、运行时 ID 和关闭操作', mode => {
    const execution = mode === 'execution';
    const id = (execution ? 'exec_' : 'sbx_') + 'a'.repeat(32);
    expect(controlledSessionMode(mode)).toBe(true);
    expect(controlledSessionMode('off')).toBe(false);
    expect(gatewaySessionMatches(mode,id)).toBe(true);
    expect(gatewaySessionMatches(execution ? 'required' : 'execution',id)).toBe(false);
    expect(gatewaySessionMatches(mode,id.slice(0,-1))).toBe(false);
    expect(gatewaySessionMatches(mode,id.toUpperCase())).toBe(false);
    const html = summary(mode);
    expect(html).toContain(execution ? '仅执行时隔离' : '整会话隔离');
    expect(html).toContain(execution ? '关闭网关会话' : '关闭并回收沙箱容器');
    if (execution) expect(html).not.toContain('容器');
  });
  it('关闭只接受明确的回执', async () => {
    vi.stubGlobal('fetch',vi.fn().mockResolvedValueOnce(Response.json({status:'pending'}))
      .mockResolvedValueOnce(Response.json({status:'closed'})));
    await expect(closeAgentSandboxSession('platform-id')).rejects.toThrow('未收到会话关闭确认');
    await expect(closeAgentSandboxSession('platform-id')).resolves.toEqual({status:'closed'});
  });
  it('创建助手拒绝将仅执行时隔离的进度升级成整会话回执', () => {
    const at='2026-12-15T05:03:08Z';
    const receipt:Session={id:'session',revision:2,builderDeploymentId:'model',draft:emptyDraft(),mode:'smart',
      turns:[{input:'要求',state:'answered',summary:[],environment:'sandbox',runner:'harness',records:[
        {step:'runtime',at,environment:'sandbox',runner:'harness'},
        {step:'reply',at},{step:'sandbox_closed',at},{step:'validated',at}]}]};
    expect(() => checkedReceipt(receipt,[{step:'runtime',at,environment:'execution',runner:'harness'}])).toThrow();
    receipt.turns[0].environment='execution';
    expect(() => checkedReceipt(receipt)).toThrow();
  });
});
