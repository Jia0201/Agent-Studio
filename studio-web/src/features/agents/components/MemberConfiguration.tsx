import { useState, useEffect, type ReactNode } from 'react';
import { KnowledgeBinding } from '@/features/knowledge/KnowledgeBinding';
import {
  Check,
  Copy,
  ChevronDown,
  Gauge,
  PanelsTopLeft,
  GitBranch,
  Plus,
  SlidersHorizontal,
  TextAlignStart,
  Trash2,
} from 'lucide-react';
import {
  Button,
  Dialog,
  DialogContent,
  DialogDescription,
  DialogTitle,
  Input,
  Select,
  Tooltip,
} from '@/shared/ui';
import type { Deployment } from '@/shared/api/client';
import type { AgentRuntimeCatalog } from '@/shared/api/runtimeApi';
import { useQuery } from '@tanstack/react-query';
import { a2uiCardsQueryKey, fetchPublishedA2uiCards } from '@/shared/api/a2uiApi';
import { A2UI_CARD_CATEGORY_LABELS } from '@agent-studio/contracts/a2ui';
import { chatModelLabel } from '@/shared/api/modelDefault';
import { clientUuid } from '@/shared/lib/uuid';
import type {
  AgentDraftDefinition,
  AgentDraftMember,
} from '@/features/agents/types';
import { ResourceBinding } from './ResourceBinding';
import { AgentAvatar, AgentIconPicker } from './AgentIconPicker';
import { NameText } from '@/shared/ui/NameText';
import { MemberParameters } from './MemberParameters';
import { RuntimeEngineSelector } from './RuntimeEngineSelector';
import { AGENT_SYSTEM_PROMPT_LIMIT } from '@agent-studio/contracts/legacy/agent/applications';
import { ExecutionLimits, ExecutionSettings } from '../creation/ExecutionSettings';
import { NativeContextSettings } from '../creation/NativeContextSettings';
import { clearCompaction, existingContextScope, type ContextScope } from '../creation/nativeContext';
import {
  executionFromDefinition,
  singleMemberDraft,
  withExecution,
  type ExecutionDraft,
} from '../creation/execution';
import { ModelRoleFields } from '../creation/ModelRoleFields';
import { chatDeployments, roleChoices } from '../creation/modelRoles';

export type ConfigTab = 'config' | 'skill' | 'mcp' | 'knowledge' | 'advanced';

const TAB_LABELS: Record<ConfigTab, string> = {
  config: 'Agent 配置',
  skill: 'Skills',
  mcp: 'MCP 工具',
  knowledge: '知识库',
  advanced: '高级设置',
};

// Hidden sections do not mount resource or parameter queries until requested.
export function MemberConfigSection({
  label,
  children,
}: {
  label: ReactNode;
  children: ReactNode;
}) {
  const [expanded, setExpanded] = useState(false);
  return (
    <details
      className="as-config-section"
      onToggle={(event) => setExpanded(event.currentTarget.open)}
    >
      <summary>{label}</summary>
      {expanded && <div className="as-config-section__body">{children}</div>}
    </details>
  );
}

export function MemberConfiguration({
  saveInHeader = false,
  creating = false,
  runtimeCatalog,
  applicationId,
  isolation,
  definition,
  publicationStatus,
  applicationNameField,
  selectedKey,
  deployments,
  deploymentsError,
  deploymentsLoading,
  reloadDeployments,
  onSelect,
  onChange,
  onSave,
  saving,
  dirty,
  validationTarget,
}: {
  saveInHeader?: boolean;
  creating?: boolean;
  runtimeCatalog?: AgentRuntimeCatalog;
  applicationId?: string | null;
  isolation?: ContextScope['isolation'];
  applicationNameField?: ReactNode;
  publicationStatus?: string;
  definition: AgentDraftDefinition;
  selectedKey?: string;
  deployments: Deployment[];
  onSelect: (key: string) => void;
  onChange: (definition: AgentDraftDefinition) => void;
  onSave: () => void;
  saving: boolean;
  dirty: boolean;
  validationTarget?: { tab: ConfigTab; fieldId?: string };
  deploymentsError?: string;
  deploymentsLoading?: boolean;
  reloadDeployments?: () => void;
}) {
  const [tab, setTab] = useState<ConfigTab>('config');
  const [copiedPrompt, setCopiedPrompt] = useState('');
  const [removing, setRemoving] = useState(false);
  const [blockedLeader, setBlockedLeader] = useState(false);
  useEffect(() => {
    if (!validationTarget) return;
    setTab(validationTarget.tab);
    if (!validationTarget.fieldId) return;
    const frame = requestAnimationFrame(() => document.getElementById(validationTarget.fieldId!)?.focus());
    return () => cancelAnimationFrame(frame);
  }, [validationTarget]);
  const member =
    definition.members.find((item) => item.key === selectedKey) ??
    definition.members[0];
  const a2uiCardsQuery = useQuery({
    enabled: tab === 'config' && Boolean(member?.a2uiEnabled),
    queryKey: [...a2uiCardsQueryKey, 'published'],
    queryFn: fetchPublishedA2uiCards,
    staleTime: 30_000,
    retry: false,
  });

  const unavailableCardIds = a2uiCardsQuery.isSuccess
    ? member?.a2uiCardIds?.filter(id => !a2uiCardsQuery.data.items.some(card => card.id === id))
    : undefined;

  if (!member) {
    return (
      <div className="as-empty-member" role="status">
        请先选择一个成员。
      </div>
    );
  }

  const execution = executionFromDefinition(definition);
  const scope = existingContextScope(definition, isolation);
  const restricted = isolation === 'required' ||
    (!!definition.runtime && definition.runtime !== 'agentscope' && isolation !== 'execution');
  const isTeam = execution.collaboration === 'teams';
  const chatModels = chatDeployments(deployments,definition.runtime,isolation);

  const updateExecution = (value: ExecutionDraft) => {
    if (value.leader !== execution.leader && definition.members[0].knowledgeBindings?.length) {
      setBlockedLeader(true);
      return;
    }
    setBlockedLeader(false);
    const next = withExecution(definition, value);
    onChange(next);
    if (next.members[0].key !== definition.members[0].key) {
      onSelect(next.members[0].key);
    }
  };

  const change = (patch: Partial<AgentDraftMember>) =>
    onChange({
      ...definition,
      members: definition.members.map((item) =>
        item.key === member.key ? { ...item, ...patch } : item
      ),
    });

  const add = (copy = false) => {
    if (restricted || definition.members.length >= 16) return;
    const key = 'member_' + clientUuid();
    const base = copy ? (member.name.trim() || '新成员').slice(0, 74) + ' 副本' : '新成员';
    const names = new Set(definition.members.map(item => item.name.trim()));
    let name = base;
    for (let n = 2; names.has(name); n++) name = base + ' ' + n;
    const next: AgentDraftMember = copy
      ? {
          ...structuredClone(member),
          key,
          name,
          allowTargets: [],
          memoryResourceIds: [],
          knowledgeBindings: [],
        }
      : {
          key,
          name,
          role: '执行成员',
          systemPrompt: '',
          deploymentId: null,
          skillVersionIds: [],
          mcpConnectionIds: [],
        };
    const updated = { ...definition, members: [...definition.members, next] };
    if (definition.kind === 'single') {
      updated.kind = 'multi';
      updated.templateKey = 'supervisor';
      if (updated.execution) {
        updated.execution = { ...updated.execution, collaboration: 'supervisor' };
      }
    }
    if (creating && updated.templateKey === 'supervisor') {
      const main = updated.members[0];
      updated.members[0] = {...main, allowTargets:[...(main.allowTargets ?? []), key]};
    }
    onChange(updated);
    onSelect(key);
  };

  const entry = member.key === definition.members[0].key;
  const policy =
    member.executionPolicy ??
    (entry
      ? { maxTurns: 8, timeoutSeconds: 120 }
      : { maxTurns: 20, timeoutSeconds: 300 });
  const showDelegation =
    definition.templateKey === 'supervisor' &&
    member.key === definition.members[0].key;

  const tabCount = (key: ConfigTab) => {
    if (key === 'skill') return member.skillVersionIds.length;
    if (key === 'mcp') return member.mcpConnectionIds.length;
    if (key === 'knowledge') return member.knowledgeBindings?.length ?? 0;
    return 0;
  };

  const copyPrompt = async () => {
    if (!member.systemPrompt) return;
    try {
      await navigator.clipboard.writeText(member.systemPrompt);
      setCopiedPrompt('已复制');
    } catch {
      setCopiedPrompt('请手动复制');
    }
    setTimeout(() => setCopiedPrompt(''), 1700);
  };

  const executionSelect = (
    <Select
      aria-label={creating && entry ? 'Agent 模型' : '成员模型配置'}
      disabled={saving}
      value={member.deploymentId ?? ''}
      onValueChange={(value) =>
        change({ deploymentId: value || null })
      }
    >
      <option value="">
        {deploymentsLoading
          ? '正在读取模型…'
          : chatModels.length
            ? execution.modelRoles ? '使用默认模型' : creating ? '选择模型（可稍后配置）' : '选择对话模型'
            : '暂无可用对话模型'}
      </option>
      {chatModels.map((item) => (
        <option key={item.id} value={item.id}>
          {chatModelLabel(item.name, item.config.model)}
        </option>
      ))}
      {member.deploymentId &&
        !chatModels.some((m) => m.id === member.deploymentId) && (
          <option value={member.deploymentId}>原模型暂不可用</option>
        )}
    </Select>
  );

  return (
    <div className="as-member-config as-member-config--page as-member-builder">
      <div className="as-member-mobile">
        <Select aria-label="当前成员" value={member.key} onValueChange={onSelect}>
          {definition.members.map((item,index) => (
            <option key={item.key} value={item.key}>
              {item.name.trim() || (index === 0 ? '主智能体' : '未命名成员')}
            </option>
          ))}
        </Select>
        <button
          type="button"
          className="as-button"
          onClick={() => add()}
          disabled={restricted || definition.members.length >= 16}
        >
          添加成员
        </button>
      </div>

      <aside className="as-member-list">
        <div className="as-pane-title">
          <strong>成员</strong>
          <span>{definition.members.length}</span>
          <Tooltip content="添加成员">
            <button
              type="button"
              className="as-icon-button"
              aria-label="添加成员"
              onClick={() => add()}
              disabled={restricted || definition.members.length >= 16}
            >
              <Plus />
            </button>
          </Tooltip>
        </div>
        <div className="as-pane-scroll">
          {definition.members.map((item, index) => (
            <button
              type="button"
              key={item.key}
              className={item.key === member.key ? 'is-active' : ''}
              onClick={() => onSelect(item.key)}
            >
              <span className="as-member-avatar">
                <AgentAvatar icon={item.icon} />
              </span>
              <span>
                <strong>
                  <NameText name={item.name.trim() || (index === 0 ? '主智能体' : '未命名成员')} />
                </strong>
                {(item.name.trim() || index > 0) && <small>
                  {definition.templateKey === 'supervisor' && index === 0
                    ? '入口 Agent'
                    : item.role}
                </small>}
              </span>
            </button>
          ))}
        </div>
      </aside>

      <section className="as-member-editor">
        <div className="as-builder-topbar">
          <nav className="as-builder-tabs" aria-label="配置分类">
            {(Object.keys(TAB_LABELS) as ConfigTab[]).map((key) => {
              const count = tabCount(key);
              return (
                <button
                  type="button"
                  key={key}
                  aria-pressed={tab === key}
                  onClick={() => setTab(key)}
                >
                  {TAB_LABELS[key]}
                  {count > 0 && <small>{count}</small>}
                </button>
              );
            })}
          </nav>
          <div className="as-builder-member-actions">
            <Tooltip content="复制成员">
              <button
                type="button"
                className="as-icon-button"
                aria-label="复制成员"
                onClick={() => add(true)}
                disabled={restricted || definition.members.length >= 16}
              >
                <Copy />
              </button>
            </Tooltip>
            <Tooltip content="移除成员">
              <button
                type="button"
                className="as-icon-button"
                aria-label="移除成员"
                disabled={
                  definition.members.length < 2 ||
                  (definition.templateKey === 'supervisor' &&
                    member.key === definition.members[0].key) ||
                  (isTeam && member.key === 'main')
                }
                onClick={() => setRemoving(true)}
              >
                <Trash2 />
              </button>
            </Tooltip>
          </div>
        </div>

        <div className="as-member-editor__content" key={`${member.key}:${tab}`}>
          {tab === 'config' && (
            <div className="as-builder-panel">
              {applicationNameField}

              <div className="as-builder-fields">
                <label className="as-builder-field">
                  <span>成员名称</span>
                  <Input
                    id="member-name"
                    required
                    value={member.name}
                    maxLength={80}
                    placeholder="填写成员名称"
                    disabled={saving}
                    onChange={(event) => change({ name: event.target.value })}
                  />
                </label>
                {entry ? (
                  <RuntimeEngineSelector
                    catalog={runtimeCatalog}
                    agentId={applicationId}
                    editor
                    value={definition.runtime ?? 'agentscope'}
                    onChange={(runtime) => onChange({
                      ...definition, runtime,
                      execution:definition.execution && clearCompaction(definition.execution),
                    })}
                    disabled={saving}
                  />
                ) : (
                  <div className="as-builder-field">
                    <span>执行模型</span>
                    {executionSelect}
                  </div>
                )}
              </div>

              {entry && <ModelRoleFields value={execution} models={roleChoices(chatModels)} onChange={updateExecution}
                disabled={saving} loading={deploymentsLoading} isolation={isolation} executionModel={executionSelect}/>}
              {deploymentsError && (
                <p role="alert" className="as-error as-builder-alert">
                  {deploymentsError}{' '}
                  {reloadDeployments && (
                    <Button size="sm" onClick={reloadDeployments}>
                      重新加载
                    </Button>
                  )}
                </p>
              )}

              <div className="as-builder-prompt-head">
                <TextAlignStart />
                <label htmlFor="member-prompt">{entry ? '主智能体描述' : '成员描述'}</label>
                <span className="as-builder-prompt-count">
                  {member.systemPrompt.length} / {AGENT_SYSTEM_PROMPT_LIMIT}
                </span>
                <Tooltip content={copiedPrompt || '复制描述'}>
                  <button
                    type="button"
                    className="as-builder-icon-btn"
                    aria-label={copiedPrompt || '复制描述'}
                    disabled={!member.systemPrompt}
                    onClick={() => void copyPrompt()}
                  >
                    {copiedPrompt === '已复制' ? <Check /> : <Copy />}
                  </button>
                </Tooltip>
              </div>
              <textarea
                id="member-prompt"
                className="as-builder-prompt"
                value={member.systemPrompt}
                maxLength={AGENT_SYSTEM_PROMPT_LIMIT}
                disabled={saving}
                placeholder="定义当前成员的职责、业务目标、约束和输出要求"
                onChange={(event) =>
                  change({ systemPrompt: event.target.value })
                }
              />

              {isolation === 'required' && definition.members.length === 1 &&
                (definition.kind === 'multi' || execution.collaboration !== 'single') && (
                <div className="as-builder-option">
                  <span>当前环境仅支持单智能体。这个草稿还保留着团队设置。</span>
                  <button type="button" className="as-button" disabled={saving}
                    onClick={() => onChange(singleMemberDraft(definition))}>转为单智能体</button>
                </div>
              )}
              <ExecutionSettings
                value={execution}
                runtime={definition.runtime}
                models={chatModels}
                isolation={isolation}
                existing={{
                  allowCollaboration:!restricted && definition.templateKey === 'supervisor' && definition.members.length > 1,
                  mainName:
                    definition.members.find((m) => m.key === 'main')?.name ??
                    '主智能体',
                }}
                disabled={saving}
                onChange={updateExecution}
              />
              <NativeContextSettings {...scope} value={execution} disabled={saving} onChange={updateExecution}/>

              {blockedLeader && !!definition.members[0].knowledgeBindings?.length &&
                <p role="alert">请先移除「{definition.members[0].name}」的知识库挂载，再切换团队负责人。</p>}
              <details className="as-builder-option as-builder-limits">
                <summary>
                  <Gauge aria-hidden="true" />
                  执行限制
                  <ChevronDown aria-hidden="true" className="as-builder-limits__chevron" />
                </summary>
                <ExecutionLimits
                  value={execution}
                  runtime={definition.runtime}
                  isolation={isolation}
                  disabled={saving}
                  onChange={updateExecution}
                />
              </details>

              {showDelegation && (
                <section className="as-builder-card">
                  <header className="as-builder-card__head">
                    <h4>
                      <GitBranch />
                      <span>委派授权</span>
                    </h4>
                    <span className="as-builder-badge">
                      已选 {member.allowTargets?.length ?? 0} 项
                    </span>
                  </header>
                  <div className="as-builder-check-grid">
                    {definition.members.slice(1).map((child) => (
                      <label className="as-checkbox-row" key={child.key}>
                        <input
                          type="checkbox"
                          checked={
                            member.allowTargets?.includes(child.key) ?? false
                          }
                          onChange={(event) =>
                            change({
                              allowTargets: event.target.checked
                                ? [...(member.allowTargets ?? []), child.key]
                                : (member.allowTargets?.filter(
                                    (key) => key !== child.key
                                  ) ?? []),
                            })
                          }
                        />
                        <NameText name={child.name} />
                      </label>
                    ))}
                  </div>
                </section>
              )}

              <section className="as-builder-option as-builder-a2ui">
                <label className="as-builder-a2ui__toggle">
                  <PanelsTopLeft aria-hidden="true" />
                  <span>A2UI 动态交互卡片</span>
                  <input
                    type="checkbox"
                    role="switch"
                    aria-label="启用 A2UI 动态交互卡片"
                    disabled={saving}
                    checked={Boolean(member.a2uiEnabled)}
                    onChange={(event) => change({ a2uiEnabled: event.target.checked })}
                  />
                </label>
                <p className="as-builder-card__desc">开启后，智能体可以把订单、查询结果等工具数据展示为交互卡片。</p>
                {member.a2uiEnabled && (
                  <div className="as-builder-a2ui-guides">
                    <div className="as-builder-a2ui-guides__head">
                      <span>挂载已发布卡片（可选，已选 {member.a2uiCardIds?.length ?? 0} / 12）</span>
                      <small>选择后，智能体会参考已发布卡片的布局，使用实际业务数据生成回复。</small>
                    </div>
                    {unavailableCardIds?.map(id => (
                      <div key={id} className="as-builder-card__desc">
                        原有卡片（尾号 {id.slice(-6)}）不在当前发布列表中。
                        <Button variant="ghost" size="sm" disabled={saving}
                          onClick={() => change({ a2uiCardIds: member.a2uiCardIds?.filter(value => value !== id) })}>
                          移除此引用
                        </Button>
                      </div>
                    ))}
                    {a2uiCardsQuery.isPending ? <p role="status">正在读取卡片…</p>
                      : a2uiCardsQuery.isError ? <p role="alert">卡片读取失败 <Button size="sm" onClick={() => void a2uiCardsQuery.refetch()}>重新加载</Button></p>
                      : a2uiCardsQuery.data?.items?.length ? (
                      <div className="as-builder-check-grid">
                        {a2uiCardsQuery.data.items.map((card) => {
                          const checked = member.a2uiCardIds?.includes(card.id) ?? false;
                          return (
                            <label className="as-checkbox-row" key={card.id}>
                              <input
                                type="checkbox"
                                disabled={
                                  saving ||
                                  (!checked && (member.a2uiCardIds?.length ?? 0) >= 12)
                                }
                                checked={checked}
                                onChange={(event) =>
                                  change({
                                    a2uiCardIds: event.target.checked
                                      ? [...(member.a2uiCardIds ?? []), card.id]
                                      : (member.a2uiCardIds?.filter((id) => id !== card.id) ?? []),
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

            </div>
          )}

          {(tab === 'skill' || tab === 'mcp') && (
            <ResourceBinding
              editor
              locked={saving}
              type={tab}
              selected={tab === 'skill' ? member.skillVersionIds : member.mcpConnectionIds}
              onChange={ids => change(tab === 'skill' ? { skillVersionIds: ids } : { mcpConnectionIds: ids })}
            />
          )}
          {tab === 'knowledge' && (
            <KnowledgeBinding editor value={member.knowledgeBindings} locked={saving} blocked={!entry}
              onChange={knowledgeBindings => change({ knowledgeBindings })} />
          )}

          {tab === 'advanced' && (
            <div className="as-builder-advanced">
              <section className="as-builder-card">
                <header className="as-builder-card__head">
                  <h4>
                    <SlidersHorizontal />
                    <span>成员身份</span>
                  </h4>
                </header>
                <div className="as-builder-identity-grid">
                  <AgentIconPicker
                    key={member.key}
                    value={member.icon}
                    onChange={(icon) => change({ icon })}
                  />
                  <div className="as-field">
                    <label htmlFor="member-role">职责</label>
                    <input
                      id="member-role"
                      required
                      value={member.role}
                      maxLength={80}
                      onChange={(event) => change({ role: event.target.value })}
                    />
                  </div>
                </div>

              </section>

              <section className="as-builder-card">
                <header className="as-builder-card__head">
                  <h4>模型参数</h4>
                </header>
                <MemberParameters
                  hideSave={saveInHeader}
                  onChooseModel={() => setTab('config')}
                  key={member.key}
                  member={member}
                  change={change}
                  onSave={onSave}
                  saving={saving}
                />
              </section>

              <section className="as-builder-card">
                <header className="as-builder-card__head">
                  <h4>上下文与运行限制</h4>
                </header>
                <div className="as-policy-grid">
                  {(!entry || !definition.execution) && (
                    <>
                      <div className="as-field">
                        <label htmlFor="member-turns">最大轮次</label>
                        <input
                          id="member-turns"
                          type="number"
                          min={1}
                          max={entry ? 32 : 100}
                          value={policy.maxTurns}
                          onChange={(event) =>
                            change({
                              executionPolicy: {
                                ...policy,
                                maxTurns: Number(event.target.value),
                              },
                            })
                          }
                        />
                      </div>
                      <div className="as-field">
                        <label htmlFor="member-timeout">超时（秒）</label>
                        <input
                          id="member-timeout"
                          type="number"
                          min={1}
                          max={entry ? 300 : 3600}
                          value={policy.timeoutSeconds}
                          onChange={(event) =>
                            change({
                              executionPolicy: {
                                ...policy,
                                timeoutSeconds: Number(event.target.value),
                              },
                            })
                          }
                        />
                      </div>
                    </>
                  )}
                  {member.contextPolicy && <small className="as-policy-grid__full as-muted">
                    历史配置仅供查看，触发比例 {member.contextPolicy.triggerRatio}，保留比例 {member.contextPolicy.reserveRatio}。
                    当前压缩参数由执行底座决定。
                  </small>}
                </div>
                <label className="as-checkbox-row">
                  <input
                    type="checkbox"
                    checked={
                      member.toolIds?.includes('application_context') ?? false
                    }
                    onChange={(event) =>
                      change({
                        toolIds: event.target.checked
                          ? [
                              ...new Set([
                                ...(member.toolIds ?? []),
                                'application_context' as const,
                              ]),
                            ]
                          : (member.toolIds ?? []).filter(
                              (id) => id !== 'application_context'
                            ),
                      })
                    }
                  />
                  <span>允许读取当前应用上下文</span>
                </label>
              </section>
            </div>
          )}
        </div>

        {!saveInHeader && (
          <footer className="as-pane-footer">
            <span>
              {dirty
                ? '未保存 · 等待发布'
                : publicationStatus === 'published'
                  ? '已发布'
                  : '已保存 · 等待发布'}
            </span>
            <button
              type="button"
              className="as-button as-button--primary"
              onClick={onSave}
              disabled={saving}
            >
              {saving ? '保存中…' : '保存'}
            </button>
          </footer>
        )}
      </section>

      <Dialog open={removing} onOpenChange={setRemoving}>
        <DialogContent className="studio-confirm-dialog">
          <DialogTitle>
            移除 <NameText name={member.name} />？
          </DialogTitle>
          <DialogDescription>
            将清理指向该成员的委派授权；历史运行和已发布版本不变。
          </DialogDescription>
          <div className="dialog-actions">
            <Button onClick={() => setRemoving(false)}>取消</Button>
            <Button
              variant="default"
              className="studio-btn-danger"
              onClick={() => {
                const remaining = definition.members
                  .filter((item) => item.key !== member.key)
                  .map((item) => ({
                    ...item,
                    allowTargets: item.allowTargets?.filter(
                      (key) => key !== member.key
                    ),
                  }));
                const next = { ...definition, members: remaining };
                onChange(singleMemberDraft(next));
                onSelect(remaining[0].key);
                setRemoving(false);
              }}
            >
              确认移除
            </Button>
          </div>
        </DialogContent>
      </Dialog>
    </div>
  );
}
