import { renderToStaticMarkup } from 'react-dom/server';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { controlledSessionMode, gatewaySessionMatches, type SessionIsolationMode } from '@agent-studio/contracts/legacy/agent/sandbox';
import { closeAgentSandboxSession, FALLBACK_RUNTIMES, isolationPolicy } from '@/shared/api/runtimeApi';
import { checkedReceipt } from '@/features/studio/builder/replyStream';
import { emptyDraft, type Session } from '@/features/studio/builder/session';
import { DebugInspectorPanel } from '../components/DebugInspectorPanel';
import { canRequestSessionTools, needsManagedService, readExecutionRunner, sessionRunner, type SessionRunner } from '../lib/sessionRunner';
import { initialExecution } from '../creation/execution';
import { executionErrorText } from '../creation/executionErrors';
import { ApiError } from '@/shared/api/client';
import type { AgentDraftDefinition } from '../types';

const noop = () => {};
const summary = (isolation?: SessionIsolationMode, runner?: SessionRunner) => renderToStaticMarkup(
  <DebugInspectorPanel events={[]} sessionId="platform-id" revision={1} dirty={false}
    runtime="agentscope" isolation={isolation} runner={runner} submissionUnknown={false} submitting={false}
    onReconcile={noop} onCloseSandbox={noop}/>
);

describe('平台隔离策略与实际回执', () => {
  afterEach(() => { vi.unstubAllGlobals(); });
  it('原生会话仅在工作台个人调试中查授权，未确认与不匹配的会话不开放', () => {
    expect(canRequestSessionTools('execution', 'managed', true)).toBe(true);
    expect(canRequestSessionTools('execution', 'managed', false)).toBe(false);
    expect(canRequestSessionTools('required', 'managed', true)).toBe(false);
    expect(canRequestSessionTools('execution', 'unconfirmed', true)).toBe(false);
    expect(canRequestSessionTools('execution', 'mismatch', true)).toBe(false);
    expect(canRequestSessionTools('off', undefined, true)).toBe(false);
    expect(canRequestSessionTools(undefined, undefined, true)).toBe(false);
    expect(canRequestSessionTools('execution', 'gateway', false)).toBe(true);
    expect(canRequestSessionTools('required', undefined, false)).toBe(true);
  });
  it('仅真实团队、记忆和高级设置需要原生执行，旧版单成员主从模板仍可使用网关', () => {
    const member = {key:'main',name:'分析助手',systemPrompt:'分析表格',role:'main',deploymentId:null,
      skillVersionIds:[],mcpConnectionIds:[],executionPolicy:{maxTurns:8,timeoutSeconds:120}};
    const draft: AgentDraftDefinition = {kind:'multi',templateKey:'supervisor',members:[member]};
    expect(needsManagedService(draft)).toBe(false);
    const execution = {...initialExecution(), collaboration:'supervisor' as const, maxIterations:8};
    expect(needsManagedService({...draft, execution})).toBe(false);
    expect(needsManagedService({...draft,members:[{...member,allowTargets:['worker']}]})).toBe(true);
    const team = {...draft, members:[member, {...member,key:'worker'}]};
    expect(needsManagedService(team)).toBe(true);
    expect(needsManagedService({...team,runtime:'pi'})).toBe(false);
    expect(needsManagedService({...team,runtime:'google-adk'})).toBe(false);
    expect(needsManagedService({...draft,members:[{...member,memoryResourceIds:['memory']}]})).toBe(true);
    expect(needsManagedService({...draft,members:[{...member,memoryWrite:'append_reply'}]})).toBe(true);
    for (const value of [{mode:'plan'}, {collaboration:'teams'}, {maxTokens:0}, {timeoutSeconds:120}] as const)
      expect(needsManagedService({...draft,execution:{...execution,...value}})).toBe(true);
  });
  it('已建会话核对平台 ID 和原生标记，不能用原生标记冒充整会话隔离', async () => {
    const identity = {id:'session-a',runner:'managed',officialSessionId:'official',officialRuntimeSessionId:'runtime'};
    vi.stubGlobal('fetch',vi.fn().mockResolvedValueOnce(Response.json(identity))
      .mockResolvedValueOnce(Response.json(identity)));
    const signal = new AbortController().signal;
    expect(await readExecutionRunner(identity.id,signal)).toBe('managed');
    expect(await readExecutionRunner('session-b',signal)).toBe('unconfirmed');
    expect(sessionRunner('required',identity)).toBe('mismatch');
    expect(sessionRunner('execution',{...identity,runner:undefined})).toBe('mismatch');
    const id = 'exec_' + 'a'.repeat(32);
    expect(sessionRunner('execution',{...identity,officialSessionId:id})).toBe('mismatch');
    expect(sessionRunner('execution',{officialSessionId:id,officialRuntimeSessionId:id})).toBe('gateway');
    expect(summary('execution','managed')).toContain('AgentScope 原生服务');
    for (const runner of ['managed','unconfirmed','mismatch'] as const) {
      const html = summary('execution',runner);
      expect(html).not.toContain('关闭网关会话');
      expect(html).not.toContain('Harness');
    }
  });
  it.each([['UNAVAILABLE','管理员'],['FILES_UNSUPPORTED','附件'],['SCRIPT_UNSUPPORTED','脚本 Skill']])(
    '原生服务错误 %s 提供针对性说明', (suffix, expected) => {
      const error = new ApiError('请求失败',422,'AGENTSCOPE_NATIVE_'+suffix);
      expect(executionErrorText(error)).toContain(expected);
    });
  it.each([
    ['SESSION_FILES_DISABLED','移除附件'],
    ['SESSION_FILE_REQUIRES_SCRIPT','PDF'],
    ['PYTHON_DEBUG_SESSION_REQUIRED','新建会话'],
    ['MANAGED_MEMBER_FORBIDDEN','入口成员'],
    ['MANAGED_SESSION_FORBIDDEN','会话归属'],
    ['MANAGED_GRANT_FORBIDDEN','工具权限'],
  ])('受限操作 %s 给出处理方式', (code, guidance) => {
    expect(executionErrorText(new ApiError('请求失败', 403, code))).toContain(guidance);
  });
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
