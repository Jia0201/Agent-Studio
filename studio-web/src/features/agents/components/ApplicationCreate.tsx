import { useState } from 'react';
import { createAgentFromDraftSchema, type CreateAgentFromDraft } from '@agent-studio/contracts/legacy/agent/applications';
import type { Deployment } from '@/shared/api/client';
import type { AgentRuntimeCatalog } from '@/shared/api/runtimeApi';
import { Button, Input, Textarea } from '@/shared/ui';
import { AgentWorkspaceShell } from '@/shared/ui/AgentWorkspaceShell';
import { defaultSandbox, editorDefinition } from '../creation/draftSettings';
import { MemberConfiguration, type ConfigTab } from './MemberConfiguration';
import type { AgentDraftDefinition } from '../types';
import { ExecutionPreview } from '../creation/ExecutionSettings';
import { executionError, executionFromDefinition, initialExecution, withExecution } from '../creation/execution';
import { chatDeployments } from '../creation/modelChoices';
import { existingContextScope, runtimeSettingError, type ContextScope } from '../creation/nativeContext';

export type AgentCreateValue = CreateAgentFromDraft;
type Isolation = ContextScope['isolation'];

export function blankApplication(deploymentId: string | null = null, _isolation?: Isolation): AgentCreateValue {
  return {
    name:'', goal:'',
    definition:withExecution({
      runtime:'agentscope', kind:'single', templateKey:'single', sandbox:defaultSandbox(),
      members:[{key:'main', role:'主智能体', name:'', systemPrompt:'', deploymentId, skillVersionIds:[], mcpConnectionIds:[]}],
    }, initialExecution()),
  };
}

export function createRequestBody({definition, name, goal}: AgentCreateValue) {
  return JSON.stringify(createAgentFromDraftSchema.parse({
    name:definition.kind === 'single' ? definition.members[0].name : name, goal, definition:editorDefinition(definition),
  }));
}

export function ApplicationNameFields({name, definition, onName}: {
  name:string; definition:AgentDraftDefinition;
  onName:(name:string)=>void;
}) {
  if (definition.kind !== 'multi') return null;
  return <div className="as-builder-field">
      <label htmlFor="agent-application-name">应用名称</label>
      <Input id="agent-application-name" value={name} required maxLength={80}
        placeholder="为多智能体应用取一个名称" onChange={event=>onName(event.target.value)}/>
  </div>;
}

export function AgentApplicationCreate({
  value, submitting = false, deployments = [], defaultId, deploymentsLoading, deploymentsError, isolation, runtimeLoading, runtimeCatalog,
  onChange, onSubmit, onCancel, reloadDeployments, previewOnly = false, error,
}: {
  value: AgentCreateValue; submitting?: boolean; isolation?: Isolation; runtimeLoading?: boolean;
  runtimeCatalog?: AgentRuntimeCatalog;
  deployments?: Deployment[]; defaultId?: string; deploymentsLoading?: boolean; deploymentsError?: string; previewOnly?: boolean;
  onChange: (value: AgentCreateValue) => void; onSubmit: (value: AgentCreateValue) => void; onCancel: () => void;
  reloadDeployments?: () => void; error?: string;
}) {
  const [selectedKey, select] = useState('main');
  const [validation, setValidation] = useState<{tab:ConfigTab; fieldId?:string; message:string}>();
  const [preview, setPreview] = useState(false);
  const definition = value.definition;
  const main = definition.members[0];
  const execution = executionFromDefinition(definition);
  const models = chatDeployments(deployments,definition.runtime,isolation);
  const invalid = executionError(execution, {existing:true}) ||
    runtimeSettingError(execution, existingContextScope(definition, isolation, deployments, defaultId));
  function change(next: AgentCreateValue) {
    setValidation(undefined);
    onChange(next);
  }
  function edit(next: AgentDraftDefinition) {
    const name = next.kind === 'single' ? next.members[0].name
      : definition.kind === 'single' ? main.name : value.name;
    change({...value,name,definition:next});
  }
  function submit() {
    if (invalid || submitting || runtimeLoading) return;
    if (previewOnly) { setPreview(true); return; }
    const unavailable = !deploymentsLoading && !deploymentsError && definition.members.find(member =>
      member.deploymentId && !models.some(model=>model.id === member.deploymentId));
    if (unavailable) {
      select(unavailable.key);
      setValidation({tab:'config',message:'请为当前底座重新选择可用的执行模型。'});
      return;
    }
    const result = createAgentFromDraftSchema.safeParse(value);
    if (result.success) { onSubmit(result.data); return; }
    const {path} = result.error.issues[0];
    const member = path[1] === 'members' && typeof path[2] === 'number' ? definition.members[path[2]] : undefined;
    if (member) select(member.key);
    const field = member ? path[3] : path[0];
    const issue = field === 'name' ? {tab:'config' as const,fieldId:member || definition.kind === 'single' ? 'member-name' : 'agent-application-name',
      message:member ? '请填写成员名称。' : '请填写应用名称。'}
      : field === 'maxInputTokens' ? {tab:'advanced' as const,fieldId:'member-max-input-tokens',
        message:'最大输入 Token 需为正整数，且不能超过模型上下文容量。'}
      : field === 'parameterSettings' ? {tab:'advanced' as const,message:'请检查模型参数，或恢复默认设置。'}
      : field === 'role' ? {tab:'advanced' as const,fieldId:'member-role',message:'请填写成员职责。'}
      : {tab:'config' as const,message:'请检查成员配置和执行设置。'};
    setValidation(issue);
  }
  return <AgentWorkspaceShell title="创建应用" toolbar={<>
    <Button variant="ghost" onClick={onCancel} disabled={submitting}>取消</Button>
    <Button variant="default" className="as-header-primary" disabled={!!invalid || runtimeLoading || submitting}
      loading={submitting} loadingLabel="创建中…" onClick={submit}>{previewOnly ? '预览配置' : '创建智能体'}</Button>
  </>}>
    <div className="as-route-body">
      {(error || validation) && <div className="as-route-warning" role="alert">{error || validation?.message}</div>}
      <div className="as-member-page" inert={submitting || undefined}>
        <MemberConfiguration saveInHeader creating defaultId={defaultId} isolation={isolation} runtimeCatalog={runtimeCatalog} definition={definition} selectedKey={selectedKey}
          applicationNameField={<ApplicationNameFields definition={definition} name={value.name}
            onName={name=>change({...value,name})}/>}
          applicationGoalField={<div className="as-builder-field as-application-goal">
              <label htmlFor="agent-goal">业务目标（可选）</label>
              <Textarea id="agent-goal" rows={2} maxLength={500} disabled={submitting} value={value.goal}
                placeholder="描述这个应用要解决的问题" onChange={event=>change({...value,goal:event.target.value})}/>
          </div>}
          onSelect={key=>{select(key);setValidation(undefined);}} onChange={edit} onSave={submit}
          deployments={deployments} deploymentsLoading={deploymentsLoading} deploymentsError={deploymentsError}
          reloadDeployments={reloadDeployments} saving={submitting} dirty validationTarget={validation}/>
      </div>
    </div>
    {previewOnly && <ExecutionPreview routed={isolation === 'execution'} models={deployments} modelId={main.deploymentId} open={preview} name={value.name}
      value={execution} resources={{skill:main.skillVersionIds,mcp:main.mcpConnectionIds}} onClose={()=>setPreview(false)}/>}
  </AgentWorkspaceShell>;
}
