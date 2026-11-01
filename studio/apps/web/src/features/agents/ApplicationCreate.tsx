import type { FormEvent } from 'react';
import { GitBranch, MessageSquare, Link2, Folder } from 'lucide-react';
import { Select } from '../../../../../packages/ui';

export type AgentCreateValue = { name: string; goal: string; kind: 'single' | 'multi'; templateKey?: 'single' | 'supervisor' | 'sequential' | 'parallel' };

export function AgentApplicationCreate({ value, errors = {}, submitting, workspaceName = '当前工作空间', onChange, onSubmit, onCancel, onExternal }: {
  value: AgentCreateValue; errors?: Partial<Record<keyof AgentCreateValue, string>>; submitting?: boolean; workspaceName?: string;
  onChange: (value: AgentCreateValue) => void; onSubmit: () => void; onCancel: () => void; onExternal?: () => void;
}) {
  const submit = (event: FormEvent) => { event.preventDefault(); onSubmit(); };
  return <form className="as-create-page" onSubmit={submit} noValidate>
    <div className="as-wizard">
      <aside className="as-wizard__steps" aria-label="创建步骤">{['基本信息', '选择模式', '配置成员'].map((step, index) => <div key={step} className={index === 0 ? 'is-active' : ''}><span>{index + 1}</span>{step}</div>)}</aside>
      <section className="as-wizard__form">
        <div className="as-eyebrow">CREATE AN APPLICATION</div><h2>从一个业务目标开始</h2><p className="as-muted">先定义要解决的问题，再选择协作方式。</p>
        <div className="as-field"><label htmlFor="agent-name">应用名称 <i>*</i></label><input id="agent-name" value={value.name} maxLength={60} placeholder="例如：售后服务助手" aria-invalid={Boolean(errors.name)} aria-describedby={errors.name ? 'agent-name-error' : undefined} onChange={event => onChange({ ...value, name: event.target.value })}/>{errors.name && <span id="agent-name-error" role="alert">{errors.name}</span>}</div>
        <div className="as-field"><label htmlFor="agent-goal">业务目标 <i>*</i></label><textarea id="agent-goal" value={value.goal} maxLength={500} placeholder="描述需要帮助的用户、任务和期望结果。" aria-invalid={Boolean(errors.goal)} aria-describedby={errors.goal ? 'agent-goal-error' : undefined} onChange={event => onChange({ ...value, goal: event.target.value })}/>{errors.goal && <span id="agent-goal-error" role="alert">{errors.goal}</span>}</div>
        <fieldset className="as-create-types"><legend>应用类型</legend>{([{ key:'single', label:'单 Agent', description:'一个成员，多项资源。', Icon:MessageSquare }, { key:'multi',label:'多 Agent',description:'按职责拆分与协作。',Icon:GitBranch }] as const).map(({key,label,description,Icon}) => <label key={key} className={value.kind === key ? 'is-selected' : ''}><input type="radio" name="agent-kind" checked={value.kind === key} onChange={() => onChange({...value,kind:key})}/><Icon aria-hidden="true"/><strong>{label}</strong><small>{description}</small></label>)}<button type="button" onClick={onExternal} disabled={!onExternal}><Link2 aria-hidden="true"/><strong>外部 Agent</strong><small>接入已有业务系统。</small></button></fieldset>
        {value.kind === 'multi' ? <div className="as-field"><label>协作模板</label><Select aria-label="协作模板" value={value.templateKey ?? 'supervisor'} onValueChange={templateKey => onChange({...value,templateKey:templateKey as AgentCreateValue['templateKey']})}><option value="supervisor">主从协作</option><option value="sequential">顺序执行</option><option value="parallel">并行汇总</option></Select></div> : <p className="as-inline-note">创建单个成员的配置，模型与资源可在下一步配置。</p>}
        <footer className="as-inline-actions"><button type="button" className="as-button" onClick={onCancel}>取消</button><button type="submit" className="as-button as-button--primary" disabled={submitting}>{submitting ? '创建中…' : '创建智能体'}</button></footer>
      </section>
      <aside className="as-summary"><h3><Folder aria-hidden="true"/>创建结果</h3><dl><div><dt>工作空间</dt><dd>{workspaceName}</dd></div><div><dt>初始状态</dt><dd>等待发布</dd></div><div><dt>部署</dt><dd>不会自动部署</dd></div><div><dt>模型调用</dt><dd>不会发起</dd></div></dl><p>先完成配置和测试，再显式发布版本。</p></aside>
    </div>
  </form>;
}
