import { useState, type FormEvent } from 'react';
import { AGENT_SYSTEM_PROMPT_LIMIT } from '@agent-studio/contracts/legacy/agent/applications';
import { ChevronDown, SlidersHorizontal } from 'lucide-react';
import { Button, Select } from '@/shared/ui';
import { ResourceBinding } from './ResourceBinding';
import { RuntimeEngineSelector } from './RuntimeEngineSelector';
import type { Deployment } from '@/shared/api/client';
import { ExecutionLimits, ExecutionPreview, ExecutionSettings } from '../creation/ExecutionSettings';
import { executionError, initialExecution, creationExecution, type ExecutionDraft } from '../creation/execution';
import { NativeContextSettings } from '../creation/NativeContextSettings';
import { clearCompaction, hasCompaction, runtimeSettingError, type ContextScope } from '../creation/nativeContext';
import { isolationPolicy } from '@/shared/api/runtimeApi';
import '../creation/create-page.css';

export type AgentCreateValue = {
  name: string;
  goal: string;
  deploymentId?: string | null;
  systemPrompt?: string;
  kind: 'single' | 'multi';
  templateKey?: 'single' | 'supervisor' | 'sequential' | 'parallel';
  runtime?: 'agentscope' | 'pi' | 'google-adk';
  execution?: ExecutionDraft;
};

export function createRequestBody(value: AgentCreateValue) {
  const execution = creationExecution(value.execution ?? {
    ...initialExecution(), collaboration: value.kind === 'multi' ? 'supervisor' : 'single',
  });
  const { name, goal, deploymentId, systemPrompt, kind, templateKey, runtime } = value;
  return JSON.stringify({
    name, goal, deploymentId, systemPrompt, kind, execution,
    ...(runtime || hasCompaction(execution) ? { runtime: runtime ?? 'agentscope' } : {}),
    templateKey: kind === 'single' ? 'single'
      : execution.collaboration === 'teams' || !templateKey || templateKey === 'single' ? 'supervisor' : templateKey,
  });
}

export function AgentApplicationCreate({ value, errors = {}, submitting, deployments = [], deploymentsLoading, deploymentsError, onChange, onSubmit, onCancel, previewOnly = false }: {
  value: AgentCreateValue; errors?: Partial<Record<keyof AgentCreateValue, string>>; submitting?: boolean; workspaceName?: string;
  deployments?: Deployment[]; deploymentsLoading?: boolean; deploymentsError?: string; previewOnly?: boolean;
  onChange: (value: AgentCreateValue) => void; onSubmit: () => void; onCancel: () => void; onExternal?: () => void;
}) {
  const [preview, setPreview] = useState(false);
  const [resource, setResource] = useState<'skill'|'mcp'>();
  const [expanded, setExpanded] = useState(false);
  const [isolation, setIsolation] = useState<ContextScope['isolation']>();
  const execution = value.execution ?? { ...initialExecution(), collaboration: value.kind === 'multi' ? 'supervisor' : 'single' };
  const scope = {runtime:value.runtime, isolation, managed:execution.members.length > 0};
  const runtimeError = runtimeSettingError(execution, scope);
  const invalid = !!(executionError(execution) || runtimeError);
  const models = deployments.filter(model => model.config.capabilities.operations.includes('chat'));
  function handleExecution(next: ExecutionDraft) {
    const single = next.collaboration === 'single';
    const template = next.collaboration !== 'teams' && value.kind === 'multi' && value.templateKey !== 'single' ? value.templateKey : 'supervisor';
    onChange({...value, execution: next, kind: single ? 'single' : 'multi', templateKey: single ? 'single' : template });
  }
  function submit(event: FormEvent) {
    event.preventDefault();
    if (submitting || invalid) return;
    if (previewOnly) setPreview(true);
    else onSubmit();
  }
  return <form className="as-create-page creation-page" onSubmit={submit} noValidate>
    <section className="creation-form">
      <div className="creation-basics">
        <div className="as-field">
          <label htmlFor="agent-name">名称 <i>*</i></label>
          <input id="agent-name" required disabled={submitting} value={value.name} maxLength={80} placeholder="例如：售后服务助手"
            aria-invalid={Boolean(errors.name)} aria-describedby={errors.name ? 'agent-name-error' : undefined}
            onChange={event => onChange({ ...value, name: event.target.value })}/>
          {errors.name && <span id="agent-name-error" role="alert">{errors.name}</span>}
        </div>
        <div className="as-field"><span>模型</span>
          <Select aria-label="Agent 模型" value={value.deploymentId ?? ''} disabled={submitting || deploymentsLoading}
            onValueChange={deploymentId => onChange({ ...value, deploymentId: deploymentId || null })}>
            <option value="">{deploymentsLoading ? '正在读取模型…' : '选择模型（可稍后配置）'}</option>
            {models.map(model => <option key={model.id} value={model.id}>{model.name} · {model.config.model}</option>)}
            {value.deploymentId && !models.some(m => m.id === value.deploymentId) && <option value={value.deploymentId}>原模型暂不可用</option>}
          </Select>
          {deploymentsError && <span role="alert">{deploymentsError}</span>}
        </div>
      </div>
      <div className="as-field">
        <label htmlFor="agent-instructions">系统提示词 <small>{value.systemPrompt?.length ?? 0} / {AGENT_SYSTEM_PROMPT_LIMIT}</small></label>
        <textarea id="agent-instructions" value={value.systemPrompt ?? ''} disabled={submitting}
          maxLength={AGENT_SYSTEM_PROMPT_LIMIT} rows={5} placeholder="描述这个智能体的职责、回答方式和执行边界。"
          onChange={event => onChange({ ...value, systemPrompt: event.target.value })}/>
      </div>
      <ExecutionSettings value={execution} runtime={value.runtime} models={models} onChange={handleExecution} disabled={submitting}
        supervisorOptions={<div className="creation-template">
          <Select aria-label="协作模式" disabled={submitting} value={value.templateKey ?? 'supervisor'}
            onValueChange={templateKey => onChange({ ...value, templateKey: templateKey as AgentCreateValue['templateKey'] })}>
            <option value="supervisor">按需委派</option><option value="sequential">顺序执行</option><option value="parallel">并行汇总</option>
          </Select>
          <small>创建后可在编排中配置成员与委派权限。</small>
        </div>}/>
      <details className="creation-more" onToggle={e => setExpanded(e.currentTarget.open)}>
        <summary><SlidersHorizontal/>进阶配置<ChevronDown/></summary>
        <div className="as-field"><label htmlFor="agent-goal">业务目标（可选）</label>
          <textarea id="agent-goal" value={value.goal} disabled={submitting} maxLength={500} rows={2}
            onChange={event => onChange({ ...value, goal: event.target.value })}/>
        </div>
        <div className="creation-resources">
          {(['skill','mcp'] as const).map(type => <Button key={type} variant="outline" disabled={submitting}
            aria-expanded={resource===type} onClick={() => setResource(resource===type ? undefined : type)}>
            {{skill:'Skills', mcp:'MCP 工具'}[type]} · {execution.resources?.[type]?.length ?? 0}
            <ChevronDown/>
          </Button>)}
        </div>
        {expanded && resource && <ResourceBinding editor locked={submitting} type={resource} selected={execution.resources?.[resource] ?? []}
          onChange={ids => handleExecution({...execution, resources:{...execution.resources, [resource]:ids}})}/>}
        <ExecutionLimits value={execution} runtime={value.runtime} onChange={handleExecution} disabled={submitting}/>
        {expanded && <div className="creation-engine"><span>应用执行底座</span>
          <RuntimeEngineSelector compact value={value.runtime ?? 'agentscope'}
            onStatusLoaded={(payload, connected) => setIsolation(connected ? isolationPolicy(payload) : undefined)}
            onChange={runtime => onChange({...value, runtime, execution:clearCompaction(execution)})} disabled={submitting || previewOnly}/>
          <small>{previewOnly ? '预览时沿用工作台设置' : '随应用配置保存并固定于新会话'}</small>
        </div>}
        {expanded && !previewOnly && <NativeContextSettings {...scope} value={execution} onChange={handleExecution} disabled={submitting}/>}
        {!previewOnly && <p>绑定到主智能体的资源会随草稿保存。可以在编排中分别调整各成员的资源与授权。</p>}
      </details>
      {runtimeError && !expanded && <p role="alert">{runtimeError}</p>}
    </section>
    <footer className="creation-actions">
      {previewOnly && <small>仅本页预览，未保存</small>}
      <Button variant="outline" disabled={submitting} onClick={onCancel}>取消</Button>
      <Button type="submit" variant="default" disabled={submitting || invalid}>
        {previewOnly ? '预览配置' : submitting ? '创建中…' : '创建智能体'}
      </Button>
    </footer>
    <ExecutionPreview models={models} modelId={value.deploymentId} open={preview} name={value.name} value={execution} onClose={() => setPreview(false)}/>
  </form>;
}
