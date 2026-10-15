import { createElement } from 'react';
import { renderToStaticMarkup } from 'react-dom/server';
import { describe, expect, it } from 'vitest';
import type { AgentEvent } from '../../../../../packages/contracts/agent';
import type { AgentRunView } from '../../../../../packages/contracts/agent/executions';
import { agentRunMessages, isAgentRunActive, mergeAgentEvents } from './useAgentDebug';
import { AgentConversationWorkspace } from './ConversationWorkspace';
import { ExecutionEvidence } from './ExecutionEvidence';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { ResourceBinding, type RuntimeResource } from './ResourceBinding';

const run:AgentRunView={id:'run-1',sessionId:'session-1',applicationVersionId:'version-1',input:'真实输入',status:'succeeded',result:{text:'**最终结果**'},errorCode:null,safeMessage:null,lastSequence:'9007199254741000',createdAt:'2026-09-22T10:00:00Z'};
const event=(sequence:string,patch:Partial<AgentEvent>={}):AgentEvent=>({schemaVersion:'agent-event/0.1.0',eventId:`event-${sequence}`,eventType:'model.call.completed',runId:run.id,sourceId:'runtime',sourceEventId:`source-${sequence}`,sourceSeq:sequence,eventSequence:sequence,occurredAt:run.createdAt,completeness:'complete',payload:{},...patch});
const noop=()=>undefined;

describe('AgentScope 真实运行展示契约',()=>{
  it('持久事件按十进制大整数去重排序，忽略其他 Run 与未分配序列',()=>{
    const merged=mergeAgentEvents([event('9007199254740993')],[event('9007199254740992'),event('9007199254740993'),event('2',{runId:'other'}),event('3',{eventSequence:undefined})],run.id);
    expect(merged.map(item=>item.eventSequence)).toEqual(['9007199254740992','9007199254740993']);
  });
  it('最终输出优先来自 Run 快照，不使用当前草稿或其他成员的事件覆盖',()=>{
    const messages=agentRunMessages([run],run.id,[event('1',{eventType:'agent.instance.completed',payload:{output:'中间成员内容'}})]);
    expect(messages.map(item=>item.content)).toEqual(['真实输入','**最终结果**']);
    expect(messages.every(item=>item.runId===run.id)).toBe(true);
  });
  it('等待时不编造输出，成员完成前只展示已提交输入',()=>{
    expect(agentRunMessages([{...run,status:'running',result:null}],run.id,[event('1')])).toHaveLength(1);
    expect(agentRunMessages([{...run,status:'running',result:null}],run.id,[event('1',{eventType:'agent.instance.completed',payload:{output:'成员真实输出'}})])[1].content).toBe('成员真实输出');
  });
  it('未知不属于活跃态，取消请求仍等待真实执行终态',()=>{
    expect(isAgentRunActive('unknown')).toBe(false);
    expect(isAgentRunActive('cancel_requested')).toBe(true);
    for(const status of ['succeeded','failed','cancelled','timed_out'] as const)expect(isAgentRunActive(status)).toBe(false);
  });
  it('正式流式事件按成员累加，中断保留内容且不拼入其他Run',()=>{
    const messages=agentRunMessages([{...run,status:'timed_out',result:null}],run.id,[event('1',{eventType:'agent.output.delta',payload:{memberKey:'A',delta:'第一'}}),event('2',{eventType:'agent.output.delta',payload:{memberKey:'B',delta:'另一成员'}}),event('3',{eventType:'agent.output.delta',payload:{memberKey:'A',delta:'部分'}}),event('4',{runId:'other',eventType:'agent.output.delta',payload:{memberKey:'A',delta:'越界'}})]);
    expect(messages.slice(1).map(item=>[item.memberLabel,item.content])).toEqual([['A','第一部分'],['B','另一成员']]);
  });
  it('某成员已完成不会遮住另一成员正在流式输出的正文',()=>{
    const messages=agentRunMessages([{...run,status:'running',result:null}],run.id,[event('1',{eventType:'agent.output.delta',payload:{memberKey:'A',delta:'片段'}}),event('2',{eventType:'agent.instance.completed',payload:{memberKey:'A',output:'完整 A'}}),event('3',{eventType:'agent.output.delta',payload:{memberKey:'B',delta:'进行中 B'}})]);
    expect(messages.slice(1).map(item=>[item.memberLabel,item.content])).toEqual([['A','完整 A'],['B','进行中 B']]);
  });
  it('手机预览显示原 Run 的失败信息和 ID，保持人工核对入口',()=>{
    const html=renderToStaticMarkup(createElement(AgentConversationWorkspace,{state:'ready',messages:[],run:{...run,status:'unknown',result:null,errorCode:'SUBMIT_UNKNOWN',safeMessage:'连接中断，结果尚未确认'},sessionId:run.sessionId,mode:'mobile',draft:'',onDraftChange:noop,onModeChange:noop,onSend:noop,onReconcile:noop}));
    expect(html).toContain('连接中断，结果尚未确认');expect(html).toContain('run-1');expect(html).toContain('核对本次提交');expect(html).toContain('aria-label="发送消息" disabled');
  });
  it('上下文展示事件内冻结请求，缺失时明确说明而非拼接',()=>{
    const props={mode:'context' as const,run,runs:[run],loading:false,onSelectRun:noop,onRefresh:noop,onContext:noop};
    const html=renderToStaticMarkup(createElement(ExecutionEvidence,{...props,events:[event('1',{eventType:'context.snapshot.created',payload:{finalRequest:{messages:[{role:'system',content:'冻结提示词'}],temperature:0}}})]}));
    expect(html).toContain('冻结提示词');expect(html).toContain('&quot;temperature&quot;: 0');
    const absent=renderToStaticMarkup(createElement(ExecutionEvidence,{...props,events:[event('1',{eventType:'context.snapshot.archive_failed',payload:{}})]}));
    expect(absent).toContain('没有可读取的请求正文');expect(absent).toContain('不能从摘要或当前配置重新拼装');
  });
  it('回答通过安全 Markdown 展示，不执行原始 HTML',()=>{
    const html=renderToStaticMarkup(createElement(AgentConversationWorkspace,{state:'ready',messages:agentRunMessages([{...run,result:{text:'## 结果\n\n**完成**\n\n<script>alert(1)</script>'}}],run.id,[]),run,sessionId:run.sessionId,mode:'web',draft:'',onDraftChange:noop,onModeChange:noop,onSend:noop}));
    expect(html).toContain('<h2>结果</h2>');expect(html).toContain('<strong>完成</strong>');expect(html).not.toContain('<script>');
  });
  it('资源绑定读取接口缓存且按版本标识选中，不把资源 ID 当 Skill 版本',()=>{
    const client=new QueryClient();
    client.setQueryData<RuntimeResource[]>(['agent-resources'],[{id:'resource-1',versionId:'version-2',name:'指令评审',type:'skill',currentRevision:2}]);
    const html=renderToStaticMarkup(createElement(QueryClientProvider,{client,children:createElement(ResourceBinding,{type:'skill',selected:['version-2'],onChange:noop,onManage:noop})}));
    expect(html).toContain('指令评审');expect(html).toContain('checked');expect(html).toContain('版本 2');expect(html).not.toContain('不在当前可用列表中');
  });
});
