import { createElement } from 'react';
import { renderToStaticMarkup } from 'react-dom/server';
import { describe, expect, it } from 'vitest';
import type { AgentEvent } from '@agent-studio/contracts/legacy/agent';
import type { AgentRunView } from '@agent-studio/contracts/legacy/agent/executions';
import { confirmedInput, latestPlanProgress, matchInputRun, agentRunMessages, agentSessionContinuation, isAgentRunActive, isAgentSubmissionUnknown, selectedAgentSession, mergeAgentEvents, nextAgentSubmission } from '@/features/agents/hooks/useAgentDebug';
import { serviceUnavailable } from '@/shared/api/errorMessage';
import {ApiError} from '@/shared/api/client';
import { AgentConversationWorkspace } from '@/features/agents/components/ConversationWorkspace';
import { ExecutionEvidence } from '@/features/agents/components/ExecutionEvidence';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { ResourceBinding, type RuntimeResource } from '@/features/agents/components/ResourceBinding';

const run:AgentRunView={id:'run-1',sessionId:'session-1',applicationVersionId:'version-1',input:'真实输入',status:'succeeded',result:{text:'**最终结果**'},errorCode:null,safeMessage:null,lastSequence:'9007199254741000',createdAt:'2026-09-22T10:00:00Z'};
const event=(sequence:string,patch:Partial<AgentEvent>={}):AgentEvent=>({schemaVersion:'agent-event/0.1.0',eventId:`event-${sequence}`,eventType:'model.call.completed',runId:run.id,sourceId:'runtime',sourceEventId:`source-${sequence}`,sourceSeq:sequence,eventSequence:sequence,occurredAt:run.createdAt,completeness:'complete',payload:{},...patch});
const noop=()=>undefined;

describe('AgentScope 真实运行展示契约',()=>{
  it('发送失败只在消息中显示一次原因，保留可重试的输入和其他操作错误',()=>{
    const reason='当前执行服务未启用多成员协作。';
    const draft='介绍一下你的核心能力与适用场景';
    const render=(error:string)=>renderToStaticMarkup(createElement(AgentConversationWorkspace,{
      state:'ready',messages:[{id:'attempt',sequence:'0',role:'user',content:draft,createdAt:run.createdAt,
        deliveryState:'failed',deliveryMessage:reason}],sessionId:'发送后创建',mode:'web',draft,error,
      onDraftChange:noop,onModeChange:noop,onSend:noop,
    }));
    const html=render(reason);
    expect(html.split(reason)).toHaveLength(2);
    expect(html).toContain('发送失败');
    expect(html).toContain(draft+'</textarea>');
    expect(html).toMatch(/aria-label="发送消息">/);
    expect(render('关闭会话失败')).toContain('关闭会话失败');
  });
  it('调试保存后沿用会话与历史并发送最新版本，已发布体验只发送部署标识',()=>{
    const options={applicationId:'app',key:'next',input:'请继续',sessionId:run.sessionId,
      applicationVersionId:'version-2',newSession:agentSessionContinuation([run]).newSession};
    const debug=nextAgentSubmission(options);
    expect(debug.body).toEqual({applicationVersionId:'version-2',sessionId:run.sessionId,input:'请继续'});
    const release=nextAgentSubmission({...options,deploymentId:'published',scriptMode:'full'});
    expect(release.url).toBe('/agent-deployments/published/runs');
    expect(release.body).toEqual({sessionId:run.sessionId,input:'请继续'});
    expect(nextAgentSubmission({...options,newSession:true}).body.sessionId).toBeUndefined();
    const latest={...run,id:'run-2',input:options.input,applicationVersionId:options.applicationVersionId};
    const messages=agentRunMessages([run,latest],latest.id,[]);
    expect(messages.filter(m=>m.role==='user').map(m=>m.content)).toEqual([run.input,options.input]);
  });
  it('只认可相同请求编号、提交会话和冻结版本的持久输入事件',()=>{
    const request={applicationId:'app', key:'key-a',body:{applicationVersionId:run.applicationVersionId,sessionId:run.sessionId,input:run.input}};
    const response={accepted:true,sessionId:run.sessionId,run:null,receipt:{studio:{requestKey:request.key},inputEventSeq:'9007199254740993',inputEventId:'source-a'}};
    const receipt=confirmedInput(request,response)!;
    expect(receipt).toMatchObject({inputEventSeq:'9007199254740993',inputEventId:'source-a'});
    expect(confirmedInput(request,{...response,sessionId:'another'})).toBeUndefined();
    expect(confirmedInput(request,{...response,receipt:{...response.receipt,studio:{requestKey:'key-b'}}})).toBeUndefined();
    for(const inputEventSeq of [undefined,'0','001','-1','1e3','99999999999999999999']) {
      expect(confirmedInput(request,{...response,receipt:{...response.receipt,inputEventSeq}})).toBeUndefined();
    }
    expect(confirmedInput({...request,body:{input:'缺少版本'}},response)).toBeUndefined();
    const matching={...run,...receipt};
    const accepted={...response,applicationVersionId:'version-2'};
    const latest=confirmedInput(request,accepted)!;
    expect(latest.applicationVersionId).toBe('version-2');
    expect(matchInputRun(latest,[matching])).toBeUndefined();
    expect(matchInputRun(latest,[{...matching,applicationVersionId:'version-2'}])?.id).toBe(run.id);
    expect(confirmedInput({...request,ticket:response},accepted)).toBeUndefined();
    expect(confirmedInput(request,{...accepted,requestKey:'other'})).toBeUndefined();
    expect(matchInputRun(receipt,[{...matching,sessionId:'another'}])).toBeUndefined();
    expect(matchInputRun(receipt,[{...matching,applicationVersionId:'other-version'}])).toBeUndefined();
    expect(matchInputRun(receipt,[{...matching,inputEventSeq:'9007199254740992'}])).toBeUndefined();
    expect(matchInputRun(receipt,[{...matching,inputEventId:'source-b'}])).toBeUndefined();
    expect(matchInputRun(receipt,[{...matching,inputEventId:undefined}])).toBeUndefined();
    expect(matchInputRun({...receipt,inputEventId:undefined},[matching])).toBeUndefined();
    expect(matchInputRun(receipt,[matching,{...matching,id:'duplicate'}])).toBeUndefined();
    expect(matchInputRun(receipt,[{...matching,id:'early',inputEventSeq:'9007199254740992'},matching])).toBe(matching);
    expect(matchInputRun({...receipt,inputEventId:undefined},[{...matching,inputEventId:undefined}])?.id).toBe(matching.id);
  });
  it('持久事件按十进制大整数去重排序，忽略其他 Run 与未分配序列',()=>{
    const merged=mergeAgentEvents([event('9007199254740993')],[event('9007199254740992'),event('9007199254740993'),event('2',{runId:'other'}),event('3',{eventSequence:undefined})],run.id);
    expect(merged.map(item=>item.eventSequence)).toEqual(['9007199254740992','9007199254740993']);
  });
  it('只展示本会话本次运行中明确可见的成功计划事件，按持久序列更新',()=>{
    const value={kind:'studio_plan',visible:true,revision:2,completed:0,total:5};
    const result=(sequence:string,patch:Record<string,unknown>={})=>event(sequence,{eventType:'tool.operation.succeeded',payload:{studioProgress:{...value,...patch}}});
    const current=result('9007199254740993');
    const progress=latestPlanProgress(run,run.sessionId,[
      current,result('9007199254740992',{revision:1,completed:3}),
      {...result('9007199254740994',{completed:4}),runId:'other'},
      {...result('9007199254740995',{completed:5}),eventType:'tool.operation.failed'},
    ]);
    expect(progress).toEqual({revision:2,completed:0,total:5});
    const html=renderToStaticMarkup(createElement(AgentConversationWorkspace,{state:'ready',messages:[],run,sessionId:run.sessionId,mode:'web',draft:'',progress,onDraftChange:noop,onModeChange:noop,onSend:noop}));
    expect(html).toContain('计划进度');
    expect(html).toContain('已完成 0 / 5 步');
    expect(latestPlanProgress(run,'other',[current])).toBeUndefined();
    expect(latestPlanProgress(run,run.sessionId,[event('2')])).toBeUndefined();
    for (const patch of [{visible:false},{visible:'true'},{kind:'other'},{revision:0},{total:0},{total:101},{completed:6},{completed:-1},{completed:1.1}]) {
      expect(latestPlanProgress(run,run.sessionId,[current,result('9007199254740994',patch)])).toBeUndefined();
    }
  });
  it('最终输出优先来自 Run 快照，不使用当前草稿或其他成员的事件覆盖',()=>{
    const messages=agentRunMessages([run],run.id,[event('1',{eventType:'agent.instance.completed',payload:{output:'中间成员内容'}})]);
    expect(messages.map(item=>item.content)).toEqual(['真实输入','**最终结果**']);
    expect(messages.every(item=>item.runId===run.id)).toBe(true);
  });
  it('只为本轮终态回答中有服务端来源的引用生成原文按钮',()=>{
    const id='11111111-1111-4111-8111-111111111111';
    const citation={baseId:id,documentId:id,name:'服务条款.md',revision:'1',number:1,
      chunk:{index:1,page:3,startLine:3,endLine:8,heading:'退货'}};
    const result={text:'退货期限为 7 天[1]，另有[2]。'};
    const messages=agentRunMessages([{...run,result,citations:[citation,{...citation,number:2,baseId:'../'},
      {...citation,number:3,name:'未引用.md'}]},{...run,result,id:'other'}],run.id,[]);
    const html=renderToStaticMarkup(createElement(AgentConversationWorkspace,{state:'ready',messages,run,sessionId:run.sessionId,mode:'web',draft:'',progress:undefined,onDraftChange:noop,onModeChange:noop,onSend:noop}));
    expect(html.match(/aria-label="查看引用 1"/g)).toHaveLength(1);
    expect(html).toContain('服务条款.md · 第 3 页 · 第 3–8 行');
    expect(html).not.toContain('查看引用 2');
    expect(html).not.toContain('未引用.md');
    expect(messages[3].citations).toBeUndefined();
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
  it('已结束的运行不锁死发送入口，结果未知仍保留警告',()=>{
    for(const status of ['failed','cancelled','timed_out','unknown'] as const){
      const html=renderToStaticMarkup(createElement(AgentConversationWorkspace,{state:'ready',messages:[],run:{...run,status,result:null},sessionId:run.sessionId,mode:'mobile',draft:'继续提问',onDraftChange:noop,onModeChange:noop,onSend:noop}));
      expect(html).not.toContain('aria-label="发送消息" disabled');
      if(status==='unknown')expect(html).toContain('执行结果未知');
    }
  });
  it('明确失败沿用会话，未知运行隔离到新会话；活跃运行仍阻止并发发送',()=>{
    expect(agentSessionContinuation([{...run,status:'failed'}])).toEqual({busy:false,newSession:false});
    expect(agentSessionContinuation([{...run,status:'unknown'}])).toEqual({busy:false,newSession:true});
    expect(agentSessionContinuation([{...run,status:'unknown'},{...run,id:'other',status:'running'}])).toEqual({busy:true,newSession:true});
  });
  it('执行前配置加载失败允许再次发送；丢失响应仍保留幂等核对',()=>{
    expect(isAgentSubmissionUnknown(new ApiError('加载失败',503,'RUNTIME_LOAD_FAILED'))).toBe(false);
    expect(isAgentSubmissionUnknown(new ApiError('未接入原生服务',503,'AGENTSCOPE_NATIVE_UNAVAILABLE'))).toBe(false);
    expect(isAgentSubmissionUnknown(new ApiError('上游调用失败',503,'AGENTSCOPE_NATIVE_CALL_FAILED'))).toBe(true);
    expect(isAgentSubmissionUnknown(new ApiError('官方回执未知',409,'DELIVERY_RESULT_UNKNOWN'))).toBe(true);
    expect(isAgentSubmissionUnknown(new ApiError('会话创建回执未知',409,'SESSION_PROVISIONING_RESULT_UNKNOWN'))).toBe(true);
    expect(isAgentSubmissionUnknown(new ApiError('未知服务错误',503))).toBe(true);
    expect(isAgentSubmissionUnknown(new TypeError('Failed to fetch'))).toBe(true);
  });
  it('失败终态不保留断线重连提示；未确认提交仍不能重复发送',()=>{
    const props={state:'ready' as const,messages:[],run:{...run,status:'failed' as const},sessionId:run.sessionId,mode:'web' as const,draft:'下一条消息',onDraftChange:noop,onModeChange:noop,onSend:noop};
    const html=renderToStaticMarkup(createElement(AgentConversationWorkspace,{...props,connectionNotice:'事件连接已断开'}));
    expect(html).not.toContain('事件连接已断开');
    expect(renderToStaticMarkup(createElement(AgentConversationWorkspace,{...props,onReconcile:noop}))).toContain('aria-label="发送消息" disabled');
  });
  it('新会话 URL 在导航同步和刷新后仍保留空会话，不回选旧运行',()=>{
    expect(selectedAgentSession(new URLSearchParams('session=new'))).toBeNull();
    expect(selectedAgentSession(new URLSearchParams('session=actual-session'))).toBe('actual-session');
    expect(selectedAgentSession(new URLSearchParams())).toBeUndefined();
  });
  it('已收到回执且未关联运行时只有一处核对入口，不叠加历史失败或接口错误',()=>{
    const html=renderToStaticMarkup(createElement(AgentConversationWorkspace,{state:'ready',experienceMode:true,
      messages:[{id:'request-uuid',role:'user',content:'问题',createdAt:run.createdAt,sequence:'0',
        deliveryState:'unknown',deliveryMessage:'请求已接收，暂未查到对应的运行记录。'}],
      run:{...run,status:'failed',result:null,errorCode:'SANDBOX_EXECUTION_FAILED'},sessionId:run.sessionId,
      error:'尚无法确认原提交。',mode:'web',draft:'',onDraftChange:noop,onModeChange:noop,onSend:noop,onReconcile:noop}));
    expect(html.match(/核对本次提交/g)).toHaveLength(1);
    expect(html.match(/请求已接收/g)).toHaveLength(1);
    expect(html).not.toMatch(/role="alert"|尚无法确认|请求编号|request-uuid|提交结果未知|JEV/i);
  });
  it('未知提交仍可明确开启新会话，但不能从原会话重复发送',()=>{
    const html=renderToStaticMarkup(createElement(AgentConversationWorkspace,{state:'ready',messages:[],sessionId:run.sessionId,mode:'web',draft:'新问题',onDraftChange:noop,onModeChange:noop,onSend:noop,onNewSession:noop,onReconcile:noop}));
    expect(html).toContain('aria-label="发送消息" disabled');expect(html).not.toContain('aria-label="新会话" disabled');expect(html).toContain('aria-label="新会话"');
  });
  it('正式流式事件按成员累加，中断保留内容且不拼入其他Run',()=>{
    const messages=agentRunMessages([{...run,status:'timed_out',result:null}],run.id,[event('1',{eventType:'agent.output.delta',payload:{memberKey:'A',delta:'第一'}}),event('2',{eventType:'agent.output.delta',payload:{memberKey:'B',delta:'另一成员'}}),event('3',{eventType:'agent.output.delta',payload:{memberKey:'A',delta:'部分'}}),event('4',{runId:'other',eventType:'agent.output.delta',payload:{memberKey:'A',delta:'越界'}})]);
    expect(messages.slice(1).map(item=>[item.memberLabel,item.content])).toEqual([['A','第一部分'],['B','另一成员']]);
  });
  it('某成员已完成不会遮住另一成员正在流式输出的正文',()=>{
    const messages=agentRunMessages([{...run,status:'running',result:null}],run.id,[event('1',{eventType:'agent.output.delta',payload:{memberKey:'A',delta:'片段'}}),event('2',{eventType:'agent.instance.completed',payload:{memberKey:'A',output:'完整 A'}}),event('3',{eventType:'agent.output.delta',payload:{memberKey:'B',delta:'进行中 B'}})]);
    expect(messages.slice(1).map(item=>[item.memberLabel,item.content])).toEqual([['A','完整 A'],['B','进行中 B']]);
  });
  it.each([
    ['HTTP_401','身份验证','凭据'], ['HTTP_403','拒绝了本次请求','访问限制'],
    ['HTTP_429','限制了本次请求','可用额度'], ['TIMEOUT','等待模型响应超时','超时设置'],
    ['CONNECTION','连接异常','网络连通性'], ['TOOL_CONTINUATION','无法接续工具调用','避免重复操作'],
    ['DNS','无法解析','域名'], ['TLS','安全的模型连接','证书'],
    ['TRUNCATED','模型响应中断','执行记录'], ['PROTOCOL','无法读取','接口协议'],
  ])('官方服务包装的模型错误 %s 通过统一提示展示原因和处理方式',(category,reason,next)=>{
    const html=renderToStaticMarkup(createElement(AgentConversationWorkspace,{state:'ready',messages:[],
      run:{...run,status:'failed',result:null,errorCode:'turn_failed',safeMessage:'MODEL_RESPONSE_UNAVAILABLE_'+category},
      sessionId:run.sessionId,mode:'web',draft:'',onDraftChange:noop,onModeChange:noop,onSend:noop}));
    expect(html).not.toContain('as-run-error');
    const card=html.split('class="form-error" role="alert"')[1]?.split('</p>')[0];
    expect(card).toContain(reason);
    expect(card).toContain(next);
    expect(html).not.toMatch(/turn_failed|MODEL_RESPONSE|Run run-1|自动重发/);
    expect(card).not.toContain('run-1');
  });
  it('识别未知工具结果和已知业务文案，不展示异常原文或底层阶段',()=>{
    const failure=(code:string,safeMessage:string,sessionId=run.sessionId)=>renderToStaticMarkup(
      createElement(AgentConversationWorkspace,{state:'ready',messages:[],sessionId,mode:'web',draft:'',
        run:{...run,status:'failed',result:null,error:{stage:'internal_stage',code,safeMessage,retryable:true}},
        onDraftChange:noop,onModeChange:noop,onSend:noop}));
    const unknown=failure('turn_failed','NATIVE_TOOL_RESULT_UNKNOWN');
    expect(unknown).toContain('工具执行结果未知');
    expect(unknown).toContain('确认前不要重复提交');
    expect(unknown).not.toMatch(/NATIVE_TOOL|internal_stage|turn_failed/);
    expect(failure('MANAGED_MEMBER_FORBIDDEN','internal error')).toContain('核对入口成员和工具授权');
    const hidden=failure('turn_failed','请求失败 Trace: secret HTTP_403');
    expect(hidden).toContain(serviceUnavailable);
    expect(hidden).not.toMatch(/secret|HTTP_403|拒绝了本次请求/);
    expect(failure('turn_failed','MODEL_RESPONSE_UNAVAILABLE_HTTP_403','other')).not.toContain('form-error');
  });
  it('手机预览保留中断说明、会话运行关联和人工核对入口',()=>{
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
