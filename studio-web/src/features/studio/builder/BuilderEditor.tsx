import { useMemo, useState } from 'react';
import { Check, Copy, TextAlignStart } from 'lucide-react';
import { KnowledgeBinding } from '@/features/knowledge/KnowledgeBinding';
import type { UseQueryResult } from '@tanstack/react-query';
import { errorText, type Deployment } from '@/shared/api/client';
import { chatModelLabel } from '@/shared/api/modelDefault';
import { Input, Select, Tooltip } from '@/shared/ui';
import { ExecutionLimits, ExecutionSettings } from '@/features/agents/creation/ExecutionSettings';
import { NativeContextSettings } from '@/features/agents/creation/NativeContextSettings';
import { ModelRoleFields } from '@/features/agents/creation/ModelRoleFields';
import { initialExecution, newApplicationExecution } from '@/features/agents/creation/execution';
import { chatDeployments, roleChoices } from '@/features/agents/creation/modelRoles';
import { clearCompaction } from '@/features/agents/creation/nativeContext';
import { ResourceBindingPanel, type useAgentResources } from '@/features/agents/components/ResourceBinding';
import type { AgentDraftDefinition } from '@/features/agents/types';
import { BuilderRuntimeField, fitsRuntime } from './BuilderRuntimeField';
import { BuilderPreview } from './BuilderPreview';
import { builderContextScope, resourceFields, type Draft, type ModelOptions } from './session';

const tabs = { config: 'Agent 配置', skill: 'Skills', mcp: 'MCP', knowledge: '知识库' };
type Tab = keyof typeof tabs;

export function BuilderEditor({ draft, savedDefinition, pending, onEdit, models, deployments, runtimeError, isolation, directory, query, locked, onKnowledge }: {
  draft: Draft; savedDefinition?: AgentDraftDefinition; pending: boolean; onEdit: (value: Draft) => void; models: Deployment[]; directory?: ModelOptions['models'];
  deployments: UseQueryResult<Deployment[]>; runtimeError: string;
  isolation?: ModelOptions['sandboxMode'];
  query: ReturnType<typeof useAgentResources>; locked: boolean; onKnowledge: () => void;
}) {
  const [tab, setTab] = useState<Tab>('config');
  const [target, setTarget] = useState('main');
  const [copied, setCopied] = useState('');
  const choices = chatDeployments(models,draft.runtime,isolation,directory);
  const selected = models.find(m => m.id === draft.deploymentId);
  const restricted = draft.runtime && draft.runtime !== 'agentscope';
  const policy = useMemo(() => !savedDefinition && isolation === 'execution'
    ? newApplicationExecution(draft.execution ?? initialExecution(), isolation)
    : draft.execution,[draft.execution,savedDefinition,isolation]);
  const patch = (change: Partial<Draft>) => onEdit({ ...draft, ...(policy && {execution:policy}), ...change });
  const members = policy && policy.collaboration !== 'single' ? policy.members : [];
  const previous = savedDefinition?.members[0];
  const lead = policy?.leader ? 'member_' + policy.leader : 'main';
  const needsReview = !!(previous && policy && policy.collaboration !== 'single' &&
    ['main', ...policy.members.map(m => 'member_' + m.id)].some(key =>
      key !== lead && savedDefinition.members.some(m => m.key === key) &&
      (previous.key !== lead || savedDefinition.execution?.collaboration !== policy.collaboration ||
        !previous.allowTargets?.includes(key))));
  const delegationNotice = needsReview ? '部分已有成员未获得委派授权。保存后，请在操场的「成员配置 → 委派授权」中核对。' : '';
  function count(key: Tab) {
    if (key === 'config') return 0;
    if (key === 'knowledge') return draft.knowledgeBindings?.length ?? 0;
    const field = resourceFields[key];
    return members.reduce((total, member) => total + (member[field]?.length ?? 0), draft[field].length);
  }
  function resourcePanel(kind: 'skill' | 'mcp') {
    const field = resourceFields[kind];
    const member = members.find(m => 'member_' + m.id === target);
    const selected = member ? member[field] ?? [] : draft[field];
    function setSelection(ids: string[]) {
      if (!member || !policy) return patch({ [field]: ids });
      patch({execution:{...policy, members:policy.members.map(m => m.id === member.id ? {...m, [field]:ids} : m)}});
    }
    return <section>
      {members.length > 0 && <div className="ab-bind-target">
        <span>挂载到</span>
        <Select aria-label={tabs[kind]+' 挂载对象'} value={member ? 'member_' + member.id : 'main'} onValueChange={setTarget}>
          <option value="main">{draft.name.trim() || '未命名'} · 主智能体</option>
          {members.map((m,i) => <option key={m.id} value={'member_' + m.id}>
            {m.name.trim() || '未命名成员 ' + (i + 1)} · {policy?.collaboration === 'supervisor' ? '子智能体' :
              m.id === policy?.leader ? '团队负责人' : '团队成员'}
          </option>)}
        </Select>
      </div>}
      <ResourceBindingPanel key={member?.id ?? 'main'} resources={query} editor type={kind}
        selected={selected} locked={locked} onChange={setSelection}/>
    </section>;
  }
  return <section className="ab-panel ab-editor" aria-label="Agent 创建配置">
    <div className="ab-editor-head">
      <nav className="ab-tabs" aria-label="配置分类">
        {(Object.keys(tabs) as Tab[]).map(key => <button key={key} aria-pressed={tab === key} onClick={() => setTab(key)}>
          {tabs[key]}{count(key) > 0 && <small>{count(key)}</small>}
        </button>)}
      </nav>
      <BuilderPreview delegationNotice={delegationNotice} draft={{...draft,execution:policy}} pending={pending} models={choices} modelsPending={deployments.isPending} query={query}/>
    </div>
    <div className="ab-editor-body" key={tab}>
      {tab === 'config' ? <>
        <div className="ab-fields">
          <label>Agent 名称<Input aria-label="Agent 名称" placeholder="填写 Agent 名称" maxLength={80}
            disabled={locked} value={draft.name} onChange={e => patch({ name:e.target.value })}/></label>
          <BuilderRuntimeField draft={draft} disabled={locked} onChange={runtime => patch({
            runtime, deploymentId:fitsRuntime(runtime, selected, directory,isolation) ? draft.deploymentId : null,
            execution:runtime === (draft.runtime ?? 'agentscope') ? policy
              : policy && clearCompaction(policy),
          })}/>
        </div>
        <ModelRoleFields value={policy} models={roleChoices(choices)} onChange={execution=>patch({execution})}
          loading={deployments.isPending} isolation={isolation} disabled={locked} executionModel={
            <Select aria-label="首页 Agent 模型连接" disabled={locked} value={draft.deploymentId ?? ''}
              onValueChange={value => patch({deploymentId:value || null})}>
              <option value="">{deployments.isPending ? '正在读取模型…' : policy?.modelRoles ? '使用默认模型' : restricted
                ? choices.length ? '请选择兼容模型' : '暂无兼容模型'
                : choices.length ? '选择对话模型' : '暂无可用对话模型'}</option>
              {choices.map(m => <option key={m.id} value={m.id}>{chatModelLabel(m.name, m.config.model)}</option>)}
              {draft.deploymentId && !choices.some(m => m.id === draft.deploymentId) && <option value={draft.deploymentId} disabled>原模型暂不可用</option>}
            </Select>
          }/>
        {runtimeError && <p className="ab-preview-note" role="alert">{runtimeError}</p>}
        {deployments.isError && <p role="alert">{errorText(deployments.error)} <button onClick={() => void deployments.refetch()}>重试</button></p>}
        <div className="ab-prompt-label">
          <TextAlignStart/><label htmlFor="builder-prompt">主智能体描述</label>
          <span>{draft.systemPrompt.length} / 32000</span>
          <Tooltip content={copied || '复制主智能体描述'}>
            <button type="button" className="ab-icon" aria-label={copied || '复制主智能体描述'} disabled={!draft.systemPrompt} onClick={async () => {
              try { await navigator.clipboard.writeText(draft.systemPrompt); setCopied('已复制'); }
              catch { setCopied('请手动复制'); }
              setTimeout(() => setCopied(''), 1700);
            }}>{copied === '已复制' ? <Check/> : <Copy/>}</button>
          </Tooltip>
        </div>
        <textarea id="builder-prompt" className="ab-prompt" aria-label="主智能体描述" maxLength={32000}
          disabled={locked} placeholder="描述角色、业务目标和工作要求" value={draft.systemPrompt}
          onChange={e => patch({ systemPrompt:e.target.value })}/>
        <ExecutionSettings allowSupervisorMembers value={policy} isolation={isolation} runtime={draft.runtime} onChange={execution => patch({ execution })}
          models={choices} disabled={locked}/>
        {delegationNotice && <p className="ab-preview-note">{delegationNotice}</p>}
        <details className="ab-execution-more">
          <summary>执行限制</summary>
          <ExecutionLimits disabled={locked} value={policy} isolation={isolation} runtime={draft.runtime} onChange={execution => patch({execution})}/>
        </details>
        <NativeContextSettings {...builderContextScope(draft, isolation)} disabled={locked} value={policy}
          onChange={execution => patch({runtime:draft.runtime ?? 'agentscope', execution})}/>
      </> : tab === 'knowledge' ? <KnowledgeBinding editor value={draft.knowledgeBindings} locked={locked} blocked={lead !== 'main'}
        onChange={knowledgeBindings => patch({knowledgeBindings})} manage={onKnowledge}/> : resourcePanel(tab)}
    </div>
  </section>;
}
