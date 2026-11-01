import {mkdtemp,readFile,writeFile,symlink} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {randomUUID} from 'node:crypto';
import {describe,it,expect} from 'vitest';
import {writeAgentConfigurationFiles} from '../../packages/domain/agent-config-files';
import {agentApplicationHash} from '../../packages/domain/agent-applications';
import {agentStateCompatibility} from '../../packages/domain/agent-state-compatibility';
import {projectTrace} from '../../apps/web/src/features/agents/trace-projection';
import {agentRunMessages} from '../../apps/web/src/features/agents/useAgentDebug';
import type {AgentEvent} from '../../packages/contracts/agent';
import type {FrozenAgentSnapshot,AgentRunView} from '../../packages/contracts/agent/executions';

describe('官方服务配置与链路投影',()=>{
  it('数据库版本生成团队和成员文件，指纹可回读，不允许路径穿越或秘密',async()=>{
    const root=await mkdtemp(join(tmpdir(),'agent-config-proof-'));
    const input={tenantId:randomUUID(),workspaceId:randomUUID(),applicationId:randomUUID(),versionId:randomUUID(),stage:'versions' as const,definition:{members:[{key:'main',name:'小智',model:{credentialId:randomUUID()}}]}};
    const result=await writeAgentConfigurationFiles(input,root);
    const manifest=JSON.parse(await readFile(join(result.directory,'manifest.json'),'utf8'));
    expect(agentApplicationHash(manifest)).toBe(result.manifestHash);
    for(const [name,hash]of Object.entries(result.files))expect(agentApplicationHash(JSON.parse(await readFile(join(result.directory,name),'utf8')))).toBe(hash);
    await expect(writeAgentConfigurationFiles({...input,definition:{members:[{key:'../escape'}]}},root)).rejects.toThrow('MEMBER_KEY_INVALID');
    await expect(writeAgentConfigurationFiles({...input,definition:{members:[],apiKey:'not-persisted'}},root)).rejects.toThrow('CONTAINS_SECRET');
    await writeFile(join(root,'not-a-directory'),'file');
    await expect(writeAgentConfigurationFiles(input,join(root,'not-a-directory'))).rejects.toThrow();
    const other=await mkdtemp(join(tmpdir(),'agent-config-symlink-'));await symlink(other,join(root,'link'));
    await expect(writeAgentConfigurationFiles(input,join(root,'link'))).rejects.toThrow('SYMLINK_DENIED');
  });
  it('仅提示词、参数、图标更新兼容；结构、模型适配、工具变更重置内部状态',()=>{
    const snapshot={templateKey:'single',members:[{key:'main',name:'main',model:{adapter:'openai_chat',model:'model-a',parameters:{temperature:0}},tools:[],skillVersionIds:[],mcpConnectionIds:[]}]} as unknown as FrozenAgentSnapshot;
    const updated=structuredClone(snapshot);updated.members[0].systemPrompt='new';updated.members[0].model.parameters.temperature=.8;updated.members[0].icon={kind:'builtin',name:'headset'};
    expect(agentStateCompatibility(updated)).toBe(agentStateCompatibility(snapshot));
    updated.members[0].model.adapter='anthropic_chat';expect(agentStateCompatibility(updated)).not.toBe(agentStateCompatibility(snapshot));
    updated.members[0].model.adapter='openai_chat';updated.members[0].skillVersionIds=[randomUUID()];expect(agentStateCompatibility(updated)).not.toBe(agentStateCompatibility(snapshot));
  });
  it('同一回复分片去重折叠，重复委派不合并，不伪造旧日志关系和耗时',()=>{
    const runId=randomUUID(),instance=randomUUID(),model=randomUUID(),reply=randomUUID();
    const event=(n:number,type:string,extra:Partial<AgentEvent>={}):AgentEvent=>({schemaVersion:'agent-event/0.1.0',eventId:randomUUID(),sourceId:'official',sourceEventId:String(n),sourceSeq:String(n),eventSequence:String(n),eventType:type,runId,instanceId:instance,spanId:model,parentSpanId:instance,occurredAt:new Date(1000+n*100).toISOString(),completeness:'redacted',payload:{memberKey:'main',frameworkEvent:{reply_id:reply}},...extra});
    const a=event(1,'agent.instance.started',{spanId:instance,parentSpanId:undefined});
    const b=event(2,'model.call.started');
    const delta=(n:number,text:string)=>event(n,'agent.output.delta',{payload:{memberKey:'main',outputGroup:`${reply}:${model}`,frameworkEvent:{reply_id:reply,delta:text}}});
    const c=delta(3,'Hello '),d=delta(4,'world');
    const end=event(6,'agent.instance.completed',{spanId:instance,parentSpanId:undefined});
    const repeated=event(7,'agent.instance.started',{instanceId:randomUUID(),spanId:randomUUID(),parentSpanId:model,payload:{memberKey:'main',frameworkEvent:{reply_id:randomUUID()}}});
    const events=[a,b,c,c,d,event(5,'model.call.completed'),end,repeated];
    const trace=projectTrace(events);
    expect(trace.calls.filter(call=>call.kind==='agent')).toHaveLength(2);
    const output=trace.calls.find(call=>call.kind==='output')!;
    expect(output.text).toBe('Hello world');expect(output.events).toHaveLength(2);expect(output.status).toBe('已完成');expect(output.parentId).toBe(`model:${model}`);
    const old=projectTrace([event(9,'model.call.completed',{spanId:undefined,instanceId:undefined,parentSpanId:undefined})]).calls[0];
    expect(old.start).toBeUndefined();expect(old.parentId).toBeUndefined();
    const run={id:runId,sessionId:randomUUID(),applicationVersionId:randomUUID(),input:'Hi',status:'running',result:null,lastSequence:'8',createdAt:a.occurredAt,errorCode:null,safeMessage:null} satisfies AgentRunView;
    expect(agentRunMessages([run],runId,events).at(-1)?.content).toBe('Hello world');
  });
});
