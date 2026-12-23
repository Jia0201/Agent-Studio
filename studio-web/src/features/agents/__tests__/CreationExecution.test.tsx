import { describe, expect, it } from 'vitest';
import { createAgentFromDraftSchema, patchAgentDraftSchema, type AgentDraftDefinition } from '@agent-studio/contracts/legacy/agent/applications';
import { blankApplication, createRequestBody } from '../components/ApplicationCreate';
import { executionError, executionFromDefinition, initialExecution, withExecution, type ExecutionDraft } from '../creation/execution';
import { runtimeSettingError } from '../creation/nativeContext';
import { editableRoles, fitsRuntime, modelRoleError } from '../creation/modelRoles';

const model = '00000000-0000-4000-8000-000000000100';
const skill = '00000000-0000-4000-8000-000000000200';
const mcp = '00000000-0000-4000-8000-000000000300';
const team: ExecutionDraft = {
  ...initialExecution(), mode:'plan', collaboration:'teams', maxTokens:0, leader:'a',
  members:[{id:'a', name:'复核', role:'检查订单', deploymentId:model}],
  resources:{skill:[skill], mcp:[mcp]}, shareProgress:false,
};

describe('Agent 操场创建的执行设置', () => {
  it('业务目标可留空，填写后随应用提交，最多 500 个字符', () => {
    const draft = blankApplication(model, 'execution');
    draft.definition.members[0].name = '售后';
    expect(JSON.parse(createRequestBody(draft)).goal).toBe('');
    const goal = '单'.repeat(500);
    expect(JSON.parse(createRequestBody({...draft, goal})).goal).toBe(goal);
    expect(() => createRequestBody({...draft, goal: goal+'一'})).toThrow();
  });
  it.each(['agentscope','pi','google-adk'] as const)('%s 可在执行时隔离中创建主从和团队，模型分工写入应用',runtime=>{
    const draft = blankApplication(model,'execution');
    draft.definition.members[0].name = '售后';
    draft.definition.runtime = runtime;
    const single=createAgentFromDraftSchema.parse(JSON.parse(createRequestBody(draft)));
    expect(single.name).toBe('售后');
    expect(single.definition.execution?.modelRoles).toEqual({decisionType:'llm'});
    for (const collaboration of ['teams','supervisor'] as const) {
      const execution = {...team,collaboration,leader:'',modelRoles:{
        decisionType:'llm' as const,decisionDeploymentId:model,orchestrationDeploymentId:skill,
      }};
      const definition = withExecution({
        ...draft.definition,kind:'multi',templateKey:'supervisor',members:[
          {...draft.definition.members[0],skillVersionIds:[skill],allowTargets:['member_a'],knowledgeBindings:[{id:skill,revision:'2'}]},
          {...draft.definition.members[0],key:'member_a',name:'复核',role:'审核',systemPrompt:'核对订单',mcpConnectionIds:[mcp]},
        ],
      },execution);
      const result = createAgentFromDraftSchema.parse(JSON.parse(createRequestBody({...draft,name:'售后团队',definition})));
      expect(result.definition).toEqual(patchAgentDraftSchema.parse({definition}).definition);
      expect(result.definition.members).toEqual(definition.members);
      expect(result.definition.execution?.modelRoles).toEqual(execution.modelRoles);
      expect(runtimeSettingError(execution,{runtime,isolation:'execution'})).toBe('');
      expect(runtimeSettingError(execution,{runtime,isolation:'required'})).toContain('执行时隔离');
      expect(runtimeSettingError({...execution,maxTokens:10},{runtime,isolation:'execution'})).toContain('Token');
      expect(runtimeSettingError({...execution,leader:'a'},{runtime,isolation:'execution'})).toContain('负责人');
      expect(runtimeSettingError(execution,{runtime,isolation:'execution',memory:true})).toContain('记忆');
    }
  });
  it('编辑时仅提交模型连接 ID，清空恢复默认，不回传后端固定的部署版本',()=>{
    const stored = {decisionType:'llm' as const,decisionDeploymentId:model,orchestrationDeploymentId:'',
      decisionPin:{id:'x'},orchestrationPin:{id:'y'}};
    const value=editableRoles(stored);
    expect(value).toEqual({decisionType:'llm',decisionDeploymentId:model});
    expect(modelRoleError(value,[])).toContain('决策模型');
    expect(modelRoleError(value,[{id:model,name:'决策',model:'A'}])).toBe('');
  });
  it.each(['pi','google-adk'] as const)('%s 在受控运行环境支持完整 OpenAI Chat URL', runtime=>{
    const deployment = {protocol:'openai',config:{endpointConfig:{chat:{adapter:'openai',addressMode:'full-url'}}}} as Parameters<typeof fitsRuntime>[1];
    expect(fitsRuntime(runtime,deployment,undefined,'execution')).toBe(true);
    expect(fitsRuntime(runtime,deployment,undefined,'required')).toBe(true);
    expect(fitsRuntime(runtime,deployment,undefined,'off')).toBe(false);
    expect(fitsRuntime(runtime,{protocol:'anthropic',config:{}} as Parameters<typeof fitsRuntime>[1],undefined,'execution')).toBe(false);
  });

  it('完整定义与编辑使用相同的字段限制，空名称和子成员知识库不能提交',()=>{
    const draft=blankApplication();
    expect(()=>createRequestBody(draft)).toThrow();
    const main={...draft.definition.members[0],name:'售后'};
    expect(()=>createRequestBody({...draft,name:'团队',definition:{
      kind:'multi',templateKey:'supervisor',members:[main,{...main,key:'child',knowledgeBindings:[{id:skill,revision:'1'}]}],
    }})).toThrow();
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
