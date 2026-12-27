import { useMemo, useState, type ReactNode } from 'react';
import { Check, Copy, PanelsTopLeft, TextAlignStart } from 'lucide-react';
import { KnowledgeBinding } from '@/features/knowledge/KnowledgeBinding';
import type { UseQueryResult } from '@tanstack/react-query';
import { useBuilderCards } from './useBuilderIndex';
import { A2UI_CARD_CATEGORY_LABELS } from '@agent-studio/contracts/a2ui';
import { errorText, type Deployment } from '@/shared/api/client';
import { chatModelLabel } from '@/shared/api/modelDefault';
import { Button, Input, Select, Tooltip } from '@/shared/ui';
import { ExecutionLimits, ExecutionSettings } from '@/features/agents/creation/ExecutionSettings';
import { NativeContextSettings } from '@/features/agents/creation/NativeContextSettings';
import { ExecutionModelField } from '@/features/agents/creation/ExecutionModelField';
import { initialExecution, executionPolicy } from '@/features/agents/creation/execution';
import { chatDeployments } from '@/features/agents/creation/modelChoices';
import { clearCompaction } from '@/features/agents/creation/nativeContext';
import { ResourceBindingPanel, type useAgentResources } from '@/features/agents/components/ResourceBinding';
import type { AgentDraftDefinition } from '@/features/agents/types';
import { BuilderRuntimeField, fitsRuntime } from './BuilderRuntimeField';
import { BuilderPreview } from './BuilderPreview';
import { builderContextScope, resourceFields, type Draft, type ModelOptions } from './session';

const tabs = { config: 'Agent 配置', skill: 'Skills', mcp: 'MCP', knowledge: '知识库' };
type Tab = keyof typeof tabs;

export function BuilderEditor({ draft, savedDefinition, pending, onEdit, models, deployments, runtimeError, isolation, directory, defaultId, query, locked, notice, onKnowledge }: {
  draft: Draft; savedDefinition?: AgentDraftDefinition; pending: boolean; onEdit: (value: Draft) => void; models: Deployment[]; directory?: ModelOptions['models']; defaultId?: string | null;
  deployments: UseQueryResult<Deployment[]>; runtimeError: string;
  isolation?: ModelOptions['sandboxMode'];
  query: ReturnType<typeof useAgentResources>; locked: boolean; notice?: ReactNode; onKnowledge: () => void;
}) {
  const [tab, setTab] = useState<Tab>('config');
  const [target, setTarget] = useState('main');
  const [copied, setCopied] = useState('');
  const a2uiCardsQuery = useBuilderCards(tab === 'config' && Boolean(draft.a2uiEnabled));
  const unavailableCardIds = a2uiCardsQuery.isSuccess
    ? draft.a2uiCardIds?.filter(id => !a2uiCardsQuery.data.items.some(card => card.id === id))
    : undefined;
  const choices = chatDeployments(models,draft.runtime,isolation,directory);
  const selected = models.find(m => m.id === draft.deploymentId);
  const restricted = draft.runtime && draft.runtime !== 'agentscope';
  const policy = useMemo(() => draft.execution ? executionPolicy(draft.execution)
    : !savedDefinition && isolation === 'execution' ? initialExecution() : undefined,
    [draft.execution, savedDefinition, isolation]);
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
    return <section className="ab-resource-pane">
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
      <BuilderPreview routed={isolation === 'execution'} delegationNotice={delegationNotice} draft={{...draft,execution:policy}} pending={pending} models={choices} modelsPending={deployments.isPending} query={query}/>
    </div>
    {notice}
    <div className={tab === 'config' ? 'ab-editor-body' : 'ab-editor-body ab-editor-body--picker'} key={tab}>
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
        <ExecutionModelField>
            <Select aria-label="首页 Agent 模型连接" disabled={locked} value={draft.deploymentId ?? ''}
              onValueChange={value => patch({deploymentId:value || null})}>
              <option value="">{deployments.isPending ? '正在读取模型…' : isolation === 'execution' ? '使用默认模型' : restricted
                ? choices.length ? '请选择兼容模型' : '暂无兼容模型'
                : choices.length ? '选择对话模型' : '暂无可用对话模型'}</option>
              {choices.map(m => <option key={m.id} value={m.id}>{chatModelLabel(m.name, m.config.model)}</option>)}
              {draft.deploymentId && !choices.some(m => m.id === draft.deploymentId) && <option value={draft.deploymentId} disabled>原模型暂不可用</option>}
            </Select>
        </ExecutionModelField>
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
        <div className="ab-runtime-settings">
          <NativeContextSettings {...builderContextScope(draft, isolation, directory ?? models, defaultId)} disabled={locked} value={policy}
            onChange={execution => patch({runtime:draft.runtime ?? 'agentscope', execution})}/>
          <section aria-label="执行限制">
            <strong>执行限制</strong>
            <ExecutionLimits disabled={locked} value={policy} isolation={isolation} runtime={draft.runtime} onChange={execution => patch({execution})}/>
          </section>
        </div>
        <section className="as-builder-option as-builder-a2ui">
          <label className="as-builder-a2ui__toggle">
            <PanelsTopLeft aria-hidden="true" />
            <span>A2UI 动态交互卡片</span>
            <input
              type="checkbox"
              role="switch"
              aria-label="启用 A2UI 动态交互卡片"
              disabled={locked}
              checked={Boolean(draft.a2uiEnabled)}
              onChange={(event) => patch({ a2uiEnabled: event.target.checked })}
            />
          </label>
          <p className="as-builder-card__desc">开启后，智能体可以把订单、查询结果等工具数据展示为交互卡片。</p>
          {draft.a2uiEnabled && (
            <div className="as-builder-a2ui-guides">
              <div className="as-builder-a2ui-guides__head">
                <span>挂载已发布卡片（可选，已选 {draft.a2uiCardIds?.length ?? 0} / 12）</span>
                <small>选择后，智能体会参考已发布卡片的布局，使用实际业务数据生成回复。</small>
              </div>
              {unavailableCardIds?.map(id => (
                <div key={id} className="as-builder-card__desc">
                  原有卡片（尾号 {id.slice(-6)}）不在当前发布列表中。
                  <Button variant="ghost" size="sm" disabled={locked}
                    onClick={() => patch({ a2uiCardIds: draft.a2uiCardIds?.filter(value => value !== id) ?? [] })}>
                    移除此引用
                  </Button>
                </div>
              ))}
              {a2uiCardsQuery.isPending ? <p role="status">正在读取卡片…</p>
                : a2uiCardsQuery.isError ? <p role="alert">卡片读取失败 <Button size="sm" onClick={() => void a2uiCardsQuery.refetch()}>重新加载</Button></p>
                : a2uiCardsQuery.data?.items?.length ? (
                  <div className="as-builder-check-grid">
                    {a2uiCardsQuery.data.items.map((card) => {
                      const checked = draft.a2uiCardIds?.includes(card.id) ?? false;
                      return (
                        <label className="as-checkbox-row" key={card.id}>
                          <input
                            type="checkbox"
                            disabled={locked || (!checked && (draft.a2uiCardIds?.length ?? 0) >= 12)}
                            checked={checked}
                            onChange={(event) =>
                              patch({
                                a2uiCardIds: event.target.checked
                                  ? [...(draft.a2uiCardIds ?? []), card.id]
                                  : (draft.a2uiCardIds?.filter((id) => id !== card.id) ?? []),
                              })
                            }
                          />
                          <span>
                            {card.document.name}
                            <small> · {A2UI_CARD_CATEGORY_LABELS[card.document.category]}</small>
                          </span>
                        </label>
                      );
                    })}
                  </div>
                ) : (
                  <p className="as-builder-card__desc">
                    当前空间暂无已发布的卡片。可前往「卡片配置」创建并发布。
                  </p>
                )}
            </div>
          )}
        </section>
      </> : tab === 'knowledge' ? <KnowledgeBinding editor value={draft.knowledgeBindings} locked={locked} blocked={lead !== 'main'}
        onChange={knowledgeBindings => patch({knowledgeBindings})} manage={onKnowledge}/> : resourcePanel(tab)}
    </div>
  </section>;
}
