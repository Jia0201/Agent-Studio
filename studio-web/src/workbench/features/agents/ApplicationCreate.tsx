import type { FormEvent } from 'react';
import { Select } from '../../../workbench-ui';
import type { Deployment } from '../../api';

export type AgentCreateValue = { name: string; goal: string; deploymentId?: string | null; systemPrompt?: string; kind: 'single' | 'multi'; templateKey?: 'single' | 'supervisor' | 'sequential' | 'parallel' };

export function AgentApplicationCreate({ value, errors = {}, submitting, deployments = [], deploymentsLoading, deploymentsError, onChange, onSubmit, onCancel }: {
  value: AgentCreateValue; errors?: Partial<Record<keyof AgentCreateValue, string>>; submitting?: boolean; workspaceName?: string;
  deployments?: Deployment[]; deploymentsLoading?: boolean; deploymentsError?: string;
  onChange: (value: AgentCreateValue) => void; onSubmit: () => void; onCancel: () => void; onExternal?: () => void;
}) {
  const submit = (event: FormEvent) => { event.preventDefault(); onSubmit(); };
  return <form className="as-create-page" onSubmit={submit} noValidate>
    <section className="as-wizard__form" style={{ maxWidth: 760, margin: '0 auto' }}>
      <h2>创建 Agent</h2>
      <div className="as-field"><label htmlFor="agent-name">名称 <i>*</i></label><input id="agent-name" value={value.name} maxLength={80} placeholder="例如：售后服务助手" aria-invalid={Boolean(errors.name)} aria-describedby={errors.name ? 'agent-name-error' : undefined} onChange={event => onChange({ ...value, name: event.target.value })}/>{errors.name && <span id="agent-name-error" role="alert">{errors.name}</span>}</div>
      <div className="as-field"><label>模型</label><Select aria-label="Agent 模型" value={value.deploymentId ?? ''} disabled={deploymentsLoading} onValueChange={deploymentId => onChange({ ...value, deploymentId: deploymentId || null })}><option value="">{deploymentsLoading ? '正在读取模型…' : '选择模型（可在保存后配置）'}</option>{deployments.filter(model => model.config.capabilities.operations.includes('chat')).map(model => <option key={model.id} value={model.id}>{model.name} · {model.config.model}</option>)}</Select>{deploymentsError && <span role="alert">{deploymentsError}</span>}</div>
      <div className="as-field"><label htmlFor="agent-instructions">系统提示词</label><textarea id="agent-instructions" value={value.systemPrompt ?? ''} maxLength={32768} rows={7} placeholder="描述这个智能体的职责、回答方式和执行边界。" onChange={event => onChange({ ...value, systemPrompt: event.target.value })}/></div>
      <details><summary>进阶配置</summary>
        <div className="as-field"><label>协作模式</label><Select aria-label="协作模式" value={value.kind === 'single' ? 'single' : value.templateKey ?? 'supervisor'} onValueChange={templateKey => onChange({ ...value, kind: templateKey === 'single' ? 'single' : 'multi', templateKey: templateKey as AgentCreateValue['templateKey'] })}><option value="single">单 Agent</option><option value="supervisor">主从协作</option><option value="sequential">顺序执行</option><option value="parallel">并行汇总</option></Select></div>
        <div className="as-field"><label htmlFor="agent-goal">业务目标（可选）</label><textarea id="agent-goal" value={value.goal} maxLength={500} rows={2} onChange={event => onChange({ ...value, goal: event.target.value })}/></div>
        <p className="as-muted">创建后可配置 Skills、MCP、协作成员及执行限制。未配置模型时可以保存，不能运行。</p>
      </details>
      <footer className="as-inline-actions"><button type="button" className="as-button" onClick={onCancel}>取消</button><button type="submit" className="as-button as-button--primary" disabled={submitting}>{submitting ? '创建中…' : '创建智能体'}</button></footer>
    </section>
  </form>;
}
