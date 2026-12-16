import { describe, expect, it } from 'vitest';
import { createAgentApplicationSchema, patchAgentDraftSchema, type AgentDraftDefinition } from '@agent-studio/contracts/legacy/agent/applications';
import { createRequestBody, type AgentCreateValue } from '../components/ApplicationCreate';
import { executionError, executionFromDefinition, initialExecution, withExecution, type ExecutionDraft } from '../creation/execution';

const base: AgentCreateValue = { name:'售后', goal:'查询订单', kind:'single', deploymentId:null };
const model = '00000000-0000-4000-8000-000000000100';
const skill = '00000000-0000-4000-8000-000000000200';
const mcp = '00000000-0000-4000-8000-000000000300';
const team: ExecutionDraft = {
  ...initialExecution(), mode:'plan', collaboration:'teams', maxTokens:0, leader:'a',
  members:[{id:'a', name:'复核', role:'检查订单', deploymentId:model}],
  resources:{skill:[skill], mcp:[mcp]}, shareProgress:false,
};

describe('Agent 操场创建的执行设置', () => {
  it('单智能体也发送明确的默认策略，计划团队一次提交完整配置与资源', () => {
    const single = createAgentApplicationSchema.parse(JSON.parse(createRequestBody(base)));
    expect(single).toEqual({...base, templateKey:'single', execution:initialExecution()});
    const body = JSON.parse(createRequestBody({...base, kind:'multi', templateKey:'parallel', execution:team}));
    expect(createAgentApplicationSchema.parse(body)).toEqual({...base, kind:'multi', templateKey:'supervisor', execution:team});
  });

  it.each(['supervisor','sequential','parallel'] as const)('保留原有 %s 模板，不把隐藏的团队成员传入接口', templateKey => {
    const execution = {...team, collaboration:'supervisor' as const};
    const legacy = {...base, kind:'multi' as const, templateKey};
    const result = JSON.parse(createRequestBody({...legacy, execution}));
    expect(result).toEqual({...legacy, execution:{...execution, members:[], leader:''}});
    expect(execution.members).toHaveLength(1);
  });

  it('允许继承默认值与显式 0，拒绝失效负责人、空团队与超限预算', () => {
    expect(executionError({...team, steps:'', replans:0, parallelism:'', rounds:''})).toBe('');
    expect(executionError({...team, leader:'removed'})).toContain('负责人');
    expect(executionError({...team, members:[]})).toContain('至少一名');
    expect(executionError({...team, steps:101})).toContain('步骤');
    expect(executionError({...team, replans:21})).toContain('重新规划');
    expect(executionError({...team, rounds:1.5})).toContain('讨论');
    expect(executionError({...team, maxTokens:2147483648})).toContain('Token');
    expect(executionError({...team, maxTokens:-1})).toContain('Token');
  });

  it('旧草稿首次添加策略继承已有的入口限制，避免新旧限制不一致', () => {
    const definition:AgentDraftDefinition = {
      kind:'single', templateKey:'single',
      members:[{key:'main',name:'客服',role:'assistant',systemPrompt:'',deploymentId:model,skillVersionIds:[],mcpConnectionIds:[],executionPolicy:{maxTurns:7,timeoutSeconds:60}}],
    };
    const value=executionFromDefinition(definition);
    expect(value).toMatchObject({maxIterations:7,timeoutSeconds:60});
    const updated=withExecution(definition,{...value,mode:'plan',maxIterations:11,timeoutSeconds:''});
    expect(updated.members[0].executionPolicy).toEqual({maxTurns:11,timeoutSeconds:120});
    expect(updated.execution).toMatchObject({maxIterations:11,timeoutSeconds:'',mode:'plan'});
  });

  it('按真实成员回读，修改策略只更新全局配置。更换负责人后原授权不得自动转移', () => {
    const {members, resources, ...policy} = team;
    const source = {deploymentId:model, skillVersionIds:[skill], mcpConnectionIds:[mcp], role:'worker'};
    const definition: AgentDraftDefinition = {
      kind:'multi', templateKey:'supervisor', execution:policy,
      members:[
        {...source, key:'member_a', name:'复核', systemPrompt:'检查订单', allowTargets:['main']},
        {...source, key:'main', name:'客服', systemPrompt:'保留提示词'},
      ],
    };
    const read = executionFromDefinition(definition);
    expect(read.members).toEqual(members);
    const edited = withExecution(definition, {...read, shareProgress:true, maxTokens:0});
    expect(edited.members).toEqual(definition.members);
    expect(edited.execution).toEqual({...policy, shareProgress:true});
    const next = withExecution(edited, {...read, leader:''});
    expect(next.members.map(m => m.key)).toEqual(['main', 'member_a']);
    expect(next.members.every(m => !m.allowTargets?.length)).toBe(true);
    expect(next.members[0].systemPrompt).toEqual('保留提示词');
    expect(next.members[0].skillVersionIds).toEqual(resources?.skill);
    expect(patchAgentDraftSchema.parse({definition:next}).definition).toEqual(next);
  });
});
