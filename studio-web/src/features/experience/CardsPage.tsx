import { useEffect, useMemo, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import {
  ArrowLeft,
  ArrowUpRight,
  Bot,
  Check,
  Code2,
  Copy,
  Download,
  Palette,
  Pencil,
  Plus,
  RotateCcw,
  Save,
  Search,
  ShieldCheck,
  Sparkles,
  Terminal,
  Trash2,
} from 'lucide-react';
import {
  Button,
  ErrorMessage,
  Field,
  Input,
  Select,
  Textarea,
  Tooltip,
} from '@/shared/ui';
import { A2uiSurfaceBlock } from '@/shared/ui/A2uiMessage';
import {
  api,
  errorText,
  formatDate,
  type Deployment,
} from '@/shared/api/client';
import { chatModelLabel } from '@/shared/api/modelDefault';
import {
  a2uiCardsQueryKey,
  a2uiSettingsQueryKey,
  createA2uiCard,
  deleteA2uiCard,
  fetchA2uiCards,
  fetchA2uiSettings,
  generateA2uiCard,
  saveA2uiSettings,
  updateA2uiCard,
} from '@/shared/api/a2uiApi';
import { StudioQueryError } from '@/features/studio/StudioDirectory';
import type { AgentApplicationList } from '@agent-studio/contracts/legacy/agent/applications';
import {
  A2UI_BASIC_CATALOG_ENTRIES,
  A2UI_CARD_CATEGORIES,
  A2UI_CARD_CATEGORY_LABELS,
  A2UI_DEMO_PRESETS,
  A2UI_REQUIRED_COMPONENTS,
  DEFAULT_A2UI_WORKSPACE_SETTINGS,
  a2uiCardGuideSchema,
  a2uiWorkspaceSettingsSchema,
  formatA2uiUserAction,
  parseA2uiMessages,
  type A2uiCardCategory,
  type A2uiCardGuide,
  type A2uiCardGuideRecord,
  type A2uiUserAction,
  type A2uiWorkspaceSettings,
} from '@agent-studio/contracts/a2ui';
import './styles/cards.css';

type CardsTab = 'guides' | 'theme' | 'agents';

interface ActionLogItem {
  id: number;
  timestamp: string;
  action: A2uiUserAction;
  followUp: string;
}

const BRAND_COLORS = [
  { label: '经典蓝', hex: '#2563eb' },
  { label: '翡翠绿', hex: '#059669' },
  { label: '靛青紫', hex: '#4f46e5' },
  { label: '琥珀橙', hex: '#d97706' },
  { label: '玫瑰红', hex: '#e11d48' },
  { label: '石墨灰', hex: '#334155' },
] as const;

const COMPONENT_CATEGORY_LABELS = {
  layout: '布局容器',
  content: '内容展示',
  input: '交互输入',
} as const;

const blankGuide = (): A2uiCardGuide => ({
  name: '',
  category: 'order',
  description: '',
  sampleData: {
    orderId: 'ORD-20261215-001',
    status: '已发货',
    amount: 299,
    currency: 'CNY',
    items: [{ name: '智能开发套件', qty: 1 }],
  },
  a2uiJsonl: A2UI_DEMO_PRESETS[0].jsonl,
});

function CardGuideEditor({
  initial,
  record,
  deployments,
  themeSettings,
  onSave,
  onBack,
  busy,
  error,
}: {
  initial: A2uiCardGuide;
  record?: A2uiCardGuideRecord;
  deployments: Deployment[];
  themeSettings: A2uiWorkspaceSettings;
  onSave: (doc: A2uiCardGuide) => Promise<boolean>;
  onBack: () => void;
  busy: boolean;
  error: string;
}) {
  const chatModels = useMemo(
    () =>
      deployments.filter((item) =>
        item.config.capabilities.operations.includes('chat')
      ),
    [deployments]
  );
  const [name, setName] = useState(initial.name);
  const [category, setCategory] = useState<A2uiCardCategory>(initial.category);
  const [description, setDescription] = useState(initial.description);
  const [sampleText, setSampleText] = useState(() =>
    JSON.stringify(initial.sampleData ?? {}, null, 2)
  );
  const [a2uiJsonl, setA2uiJsonl] = useState(initial.a2uiJsonl);
  const [selectedModel, setSelectedModel] = useState(
    () => chatModels[0]?.id ?? ''
  );
  const [generating, setGenerating] = useState(false);
  const [localError, setLocalError] = useState('');
  const [genNotice, setGenNotice] = useState('');
  const [actions, setActions] = useState<ActionLogItem[]>([]);

  useEffect(() => {
    if (!selectedModel && chatModels[0]?.id) {
      setSelectedModel(chatModels[0].id);
    }
  }, [chatModels, selectedModel]);

  const parsedSample = useMemo(() => {
    try {
      const value: unknown = JSON.parse(sampleText);
      if (!value || typeof value !== 'object' || Array.isArray(value)) {
        return { value: null as Record<string, unknown> | null, error: '业务样例必须是 JSON 对象（{ ... }）。' };
      }
      return { value: value as Record<string, unknown>, error: '' };
    } catch {
      return { value: null as Record<string, unknown> | null, error: '业务样例 JSON 格式有误，请修正后再生成或保存。' };
    }
  }, [sampleText]);

  const parsedMessages = useMemo(() => parseA2uiMessages(a2uiJsonl), [a2uiJsonl]);

  const handleGenerate = async () => {
    if (!selectedModel) {
      setLocalError('请先在「模型管理」配置至少一个对话模型后再使用 AI 生成。');
      return;
    }
    if (!parsedSample.value) {
      setLocalError(parsedSample.error);
      return;
    }
    if (!description.trim()) {
      setLocalError('请先填写“适用场景与交互说明”，模型会据此决定布局与按钮。');
      return;
    }
    setGenerating(true);
    setLocalError('');
    setGenNotice('');
    try {
      const result = await generateA2uiCard({
        deploymentId: selectedModel,
        name: name.trim() || undefined,
        category,
        scenario: description.trim(),
        sampleData: parsedSample.value,
      });
      setA2uiJsonl(result.a2uiJsonl);
      setActions([]);
      setGenNotice(
        `已由真实模型生成 A2UI 卡片（遵守空间 ${result.allowedComponents.length} 个白名单组件），可直接点击右侧卡片测试交互。`
      );
    } catch (cause) {
      setLocalError(errorText(cause));
    } finally {
      setGenerating(false);
    }
  };

  const handleSave = async () => {
    if (!parsedSample.value) {
      setLocalError(parsedSample.error);
      return;
    }
    if (parsedMessages.length === 0) {
      setLocalError('当前 A2UI 卡片内容无法解析，请先用 AI 生成或修正 JSONL。');
      return;
    }
    const check = a2uiCardGuideSchema.safeParse({
      name,
      category,
      description,
      sampleData: parsedSample.value,
      a2uiJsonl,
    });
    if (!check.success) {
      setLocalError(check.error.issues[0].message);
      return;
    }
    setLocalError('');
    await onSave(check.data);
  };

  return (
    <section className="studio-directory a2ui-editor-page">
      <div className="studio-content-toolbar">
        <Button variant="ghost" onClick={onBack}>
          <ArrowLeft />
          返回卡片范例
        </Button>
        <span className="a2ui-editor-heading">
          {record ? `编辑卡片范例 · v${record.revision}` : '新建业务卡片范例'}
        </span>
        <span className="studio-toolbar-spacer" />
        <Button
          variant="default"
          loading={busy}
          loadingLabel="保存中…"
          disabled={busy || generating}
          onClick={() => void handleSave()}
        >
          <Save />
          保存范例
        </Button>
      </div>

      <div className="a2ui-workbench a2ui-workbench--editor">
        <div className="a2ui-editor-form">
          <ErrorMessage message={error || localError} />
          {genNotice && (
            <p className="a2ui-success-banner" role="status">
              <Sparkles aria-hidden="true" />
              {genNotice}
            </p>
          )}

          <section className="a2ui-panel">
            <h3>1. 业务场景定义（供 Agent 选择卡片参考）</h3>
            <div className="a2ui-form-row">
              <Field label="卡片范例名称">
                <Input
                  aria-label="卡片范例名称"
                  maxLength={64}
                  placeholder="例如：订单详情动态卡"
                  value={name}
                  onChange={(event) => setName(event.target.value)}
                />
              </Field>
              <Field label="业务分类">
                <Select
                  aria-label="业务分类"
                  value={category}
                  onValueChange={(value) => setCategory(value as A2uiCardCategory)}
                >
                  {A2UI_CARD_CATEGORIES.map((key) => (
                    <option key={key} value={key}>
                      {A2UI_CARD_CATEGORY_LABELS[key]}
                    </option>
                  ))}
                </Select>
              </Field>
            </div>
            <Field
              label="适用场景与交互说明（会随挂载进入 Agent 上下文）"
              hint="描述何时使用此布局、希望突出哪些指标以及包含哪些操作按钮（如“查看物流”、“申请售后”）。"
            >
              <Textarea
                aria-label="适用场景与交互说明"
                maxLength={500}
                rows={3}
                placeholder="当用户查询订单详情或物流进度时参考此布局，展示订单号、实付金额、预计送达时间，并附带“查看物流”和“申请售后”按钮。"
                value={description}
                onChange={(event) => setDescription(event.target.value)}
              />
            </Field>
          </section>

          <section className="a2ui-panel">
            <header className="a2ui-panel__head">
              <div>
                <h3>2. 粘贴业务样例 JSON 并用 AI 生成动态卡片</h3>
                <small>直接粘贴你的 MCP / HTTP 查单接口返回样例，真实模型将按当前空间组件白名单拼装卡片。</small>
              </div>
            </header>
            <Textarea
              aria-label="业务样例 JSON"
              className="a2ui-code-input"
              rows={7}
              value={sampleText}
              onChange={(event) => setSampleText(event.target.value)}
              spellCheck={false}
            />
            {parsedSample.error && <ErrorMessage message={parsedSample.error} />}
            <div className="a2ui-generate-bar">
              <Select
                aria-label="选择生成模型"
                value={selectedModel}
                onValueChange={setSelectedModel}
                disabled={chatModels.length === 0 || generating}
              >
                {chatModels.length === 0 ? (
                  <option value="">请先配置对话模型</option>
                ) : (
                  chatModels.map((model) => (
                    <option key={model.id} value={model.id}>
                      {chatModelLabel(model.config.name, model.config.model)}
                    </option>
                  ))
                )}
              </Select>
              <Button
                variant="default"
                loading={generating}
                loadingLabel="AI 生成中…"
                disabled={generating || chatModels.length === 0 || Boolean(parsedSample.error)}
                onClick={() => void handleGenerate()}
              >
                <Sparkles />
                AI 动态生成卡片
              </Button>
            </div>
          </section>

          <details className="a2ui-panel a2ui-advanced-details">
            <summary>
              <Code2 aria-hidden="true" />
              <span>高级：查看 / 微调 A2UI v1.0 JSONL（已解析 {parsedMessages.length} 条消息）</span>
            </summary>
            <div className="a2ui-advanced-body">
              <div className="a2ui-preset-strip">
                <span>快速载入基础结构：</span>
                {A2UI_DEMO_PRESETS.map((preset) => (
                  <button
                    key={preset.id}
                    type="button"
                    onClick={() => {
                      setA2uiJsonl(preset.jsonl);
                      setSampleText(JSON.stringify(preset.sampleData, null, 2));
                      if (!name.trim()) setName(preset.title);
                      if (!description.trim()) setDescription(preset.description);
                      setCategory(preset.category);
                    }}
                  >
                    {preset.title}
                  </button>
                ))}
              </div>
              <Textarea
                aria-label="A2UI JSONL 编辑器"
                className="a2ui-code-input a2ui-code-input--tall"
                value={a2uiJsonl}
                onChange={(event) => setA2uiJsonl(event.target.value)}
                spellCheck={false}
              />
            </div>
          </details>
        </div>

        <aside className="a2ui-workbench-preview">
          <div className="studio-preview-chrome">
            <span />
            <span />
            <span />
          </div>
          <header>
            <strong>实时渲染预览（套用当前空间主题）</strong>
            <span className="studio-status studio-status--succeeded">可交互</span>
          </header>
          <div className="a2ui-preview-canvas">
            <A2uiSurfaceBlock
              messages={parsedMessages}
              themeSettings={themeSettings}
              onAction={(action) => {
                setActions((current) => [
                  {
                    id: Date.now() + Math.random(),
                    timestamp: new Date().toLocaleTimeString('zh-CN', { hour12: false }),
                    action,
                    followUp: formatA2uiUserAction(action),
                  },
                  ...current.slice(0, 8),
                ]);
              }}
            />
          </div>
          <div className="a2ui-action-console" aria-label="交互回传日志">
            <div className="a2ui-action-console__head">
              <span>
                <Terminal aria-hidden="true" />
                userAction 回传监视器
              </span>
              {actions.length > 0 && (
                <button type="button" onClick={() => setActions([])}>
                  清空
                </button>
              )}
            </div>
            {actions.length === 0 ? (
              <p className="a2ui-action-empty">
                点击预览卡片中的按钮或填写表单，这里会实时展示回传给 Agent 的结构化消息。
              </p>
            ) : (
              <ul className="a2ui-action-list">
                {actions.map((item) => (
                  <li key={item.id}>
                    <div>
                      <strong>{item.action.name}</strong>
                      <small>{item.timestamp}</small>
                    </div>
                    <pre>{item.followUp}</pre>
                  </li>
                ))}
              </ul>
            )}
          </div>
        </aside>
      </div>
    </section>
  );
}

export function CardsPage({
  editId,
  deployments = [],
  onHref,
}: {
  editId?: string;
  deployments?: Deployment[];
  onHref: (href: string) => void;
}) {
  const client = useQueryClient();
  const [tab, setTab] = useState<CardsTab>('guides');
  const [search, setSearch] = useState('');
  const [category, setCategory] = useState<'all' | A2uiCardCategory>('all');
  const [creating, setCreating] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [notice, setNotice] = useState('');

  const cardsQuery = useQuery({
    queryKey: a2uiCardsQueryKey,
    queryFn: fetchA2uiCards,
  });

  const settingsQuery = useQuery({
    queryKey: a2uiSettingsQueryKey,
    queryFn: fetchA2uiSettings,
  });

  const appsQuery = useQuery({
    queryKey: ['a2ui-linked-applications'],
    queryFn: () => api<AgentApplicationList>('/agent-applications?limit=100'),
    enabled: tab === 'agents',
  });

  const activeSettings =
    settingsQuery.data?.settings ?? DEFAULT_A2UI_WORKSPACE_SETTINGS;
  const [themeDraft, setThemeDraft] = useState<A2uiWorkspaceSettings>(activeSettings);
  const [themeDirty, setThemeDirty] = useState(false);

  useEffect(() => {
    if (settingsQuery.data?.settings && !themeDirty) {
      setThemeDraft(settingsQuery.data.settings);
    }
  }, [settingsQuery.data, themeDirty]);

  const items = cardsQuery.data?.items ?? [];
  const editingRecord = editId ? items.find((item) => item.id === editId) : undefined;

  const filteredCards = items.filter((item) => {
    const matchCategory =
      category === 'all' || item.document.category === category;
    const keyword = search.trim().toLowerCase();
    const matchSearch =
      !keyword ||
      `${item.document.name} ${item.document.description}`
        .toLowerCase()
        .includes(keyword);
    return matchCategory && matchSearch;
  });

  const invalidateCards = async () => {
    await Promise.all([
      client.invalidateQueries({ queryKey: a2uiCardsQueryKey }),
      client.invalidateQueries({ queryKey: ['studio-overview', 'totals'] }),
    ]);
  };

  const handleSaveCard = async (doc: A2uiCardGuide) => {
    setBusy(true);
    setError('');
    try {
      if (editingRecord) {
        await updateA2uiCard(editingRecord.id, editingRecord.revision, doc);
        setNotice(`已保存「${doc.name}」的更新。`);
      } else {
        await createA2uiCard(doc);
        setNotice(`已创建卡片范例「${doc.name}」，现在可在 Agent 编排中勾选挂载。`);
      }
      await invalidateCards();
      setCreating(false);
      onHref('/cards');
      return true;
    } catch (cause) {
      setError(errorText(cause));
      return false;
    } finally {
      setBusy(false);
    }
  };

  const handleDeleteCard = async (record: A2uiCardGuideRecord) => {
    setBusy(true);
    setError('');
    try {
      await deleteA2uiCard(record.id);
      await invalidateCards();
      setNotice(`已删除卡片范例「${record.document.name}」。`);
    } catch (cause) {
      setError(errorText(cause));
    } finally {
      setBusy(false);
    }
  };

  const handleDuplicateCard = async (record: A2uiCardGuideRecord) => {
    setBusy(true);
    setError('');
    try {
      await createA2uiCard({
        ...record.document,
        name: `${record.document.name.slice(0, 58)} 副本`,
      });
      await invalidateCards();
      setNotice(`已复制「${record.document.name}」。`);
    } catch (cause) {
      setError(errorText(cause));
    } finally {
      setBusy(false);
    }
  };

  const handleImportPresets = async () => {
    setBusy(true);
    setError('');
    try {
      const existingNames = new Set(items.map((item) => item.document.name));
      let added = 0;
      for (const preset of A2UI_DEMO_PRESETS) {
        if (existingNames.has(preset.title)) continue;
        await createA2uiCard({
          name: preset.title,
          category: preset.category,
          description: preset.description,
          sampleData: preset.sampleData,
          a2uiJsonl: preset.jsonl,
        });
        added++;
      }
      await invalidateCards();
      setNotice(
        added > 0
          ? `已导入 ${added} 套官方业务卡片范例，可直接编辑或挂载到 Agent。`
          : '官方 3 套业务范例均已存在于当前空间。'
      );
    } catch (cause) {
      setError(errorText(cause));
    } finally {
      setBusy(false);
    }
  };

  const updateTheme = (patch: Partial<A2uiWorkspaceSettings>) => {
    setThemeDraft((current) => ({ ...current, ...patch }));
    setThemeDirty(true);
  };

  const toggleComponent = (name: string) => {
    if ((A2UI_REQUIRED_COMPONENTS as readonly string[]).includes(name)) return;
    const exists = themeDraft.allowedComponents.includes(name);
    const next = exists
      ? themeDraft.allowedComponents.filter((item) => item !== name)
      : [...themeDraft.allowedComponents, name];
    updateTheme({ allowedComponents: next });
  };

  const handleSaveTheme = async () => {
    const parsed = a2uiWorkspaceSettingsSchema.safeParse(themeDraft);
    if (!parsed.success) {
      setError(parsed.error.issues[0].message);
      return;
    }
    setBusy(true);
    setError('');
    try {
      const updated = await saveA2uiSettings(
        parsed.data,
        settingsQuery.data?.revision
      );
      client.setQueryData(a2uiSettingsQueryKey, updated);
      setThemeDraft(updated.settings);
      setThemeDirty(false);
      setNotice('空间 A2UI 主题与组件白名单已保存，并同步生效到对话渲染与 Agent 编译。');
    } catch (cause) {
      setError(errorText(cause));
    } finally {
      setBusy(false);
    }
  };

  if (creating || editId) {
    if (editId && cardsQuery.isPending) {
      return (
        <section className="studio-directory">
          <div className="studio-loading" role="status">
            正在读取卡片范例…
          </div>
        </section>
      );
    }
    if (editId && !editingRecord) {
      return (
        <section className="studio-directory">
          <div className="studio-empty-inline">
            <strong>卡片范例不存在或已删除</strong>
            <Button onClick={() => onHref('/cards')}>返回卡片配置</Button>
          </div>
        </section>
      );
    }
    return (
      <CardGuideEditor
        key={editingRecord?.id ?? 'new'}
        initial={editingRecord?.document ?? blankGuide()}
        record={editingRecord}
        deployments={deployments}
        themeSettings={activeSettings}
        onSave={handleSaveCard}
        onBack={() => {
          setCreating(false);
          setError('');
          onHref('/cards');
        }}
        busy={busy}
        error={error}
      />
    );
  }

  return (
    <section className="studio-directory a2ui-studio-page">
      <div className="studio-content-toolbar">
        <nav className="a2ui-top-tabs" aria-label="卡片管理视图">
          <button
            type="button"
            aria-pressed={tab === 'guides'}
            onClick={() => setTab('guides')}
          >
            <Sparkles aria-hidden="true" />
            <span>业务卡片范例</span>
            <small>{items.length}</small>
          </button>
          <button
            type="button"
            aria-pressed={tab === 'theme'}
            onClick={() => setTab('theme')}
          >
            <Palette aria-hidden="true" />
            <span>主题与组件白名单</span>
            <small>{activeSettings.allowedComponents.length}/{A2UI_BASIC_CATALOG_ENTRIES.length}</small>
          </button>
          <button
            type="button"
            aria-pressed={tab === 'agents'}
            onClick={() => setTab('agents')}
          >
            <Bot aria-hidden="true" />
            <span>关联智能体</span>
          </button>
        </nav>

        <span className="studio-toolbar-spacer" />

        {tab === 'guides' && (
          <>
            <Button
              variant="ghost"
              disabled={busy}
              onClick={() => void handleImportPresets()}
            >
              <Download />
              导入官方预设
            </Button>
            <Button
              variant="default"
              disabled={busy}
              onClick={() => {
                setError('');
                setCreating(true);
              }}
            >
              <Plus />
              AI 生成 / 新建范例
            </Button>
          </>
        )}

        {tab === 'theme' && (
          <>
            <Button
              variant="ghost"
              disabled={busy}
              onClick={() => {
                setThemeDraft(DEFAULT_A2UI_WORKSPACE_SETTINGS);
                setThemeDirty(true);
              }}
            >
              <RotateCcw />
              恢复默认
            </Button>
            <Button
              variant="default"
              loading={busy}
              loadingLabel="保存中…"
              disabled={busy || !themeDirty}
              onClick={() => void handleSaveTheme()}
            >
              <Save />
              保存空间配置
            </Button>
          </>
        )}
      </div>

      <div className="studio-directory-scroll a2ui-studio-scroll">
        <ErrorMessage message={error} />
        {notice && (
          <p className="a2ui-success-banner" role="status">
            <Check aria-hidden="true" />
            {notice}
          </p>
        )}

        {tab === 'guides' && (
          <>
            <div className="a2ui-filter-bar">
              <label className="studio-search-field">
                <Search />
                <Input
                  type="search"
                  aria-label="搜索卡片范例"
                  placeholder="搜索范例名称、适用业务场景…"
                  value={search}
                  onChange={(event) => setSearch(event.target.value)}
                />
              </label>
              <Select
                aria-label="卡片业务分类"
                value={category}
                onValueChange={(value) =>
                  setCategory(value as 'all' | A2uiCardCategory)
                }
              >
                <option value="all">全部业务分类</option>
                {A2UI_CARD_CATEGORIES.map((key) => (
                  <option key={key} value={key}>
                    {A2UI_CARD_CATEGORY_LABELS[key]}
                  </option>
                ))}
              </Select>
            </div>

            {cardsQuery.isPending ? (
              <div className="studio-loading" role="status">
                正在读取卡片范例…
              </div>
            ) : cardsQuery.isError ? (
              <StudioQueryError
                error={cardsQuery.error}
                retry={() => void cardsQuery.refetch()}
              />
            ) : filteredCards.length === 0 ? (
              <div className="studio-empty-inline a2ui-empty-guide">
                <strong>
                  {items.length > 0
                    ? '没有符合条件的卡片范例'
                    : '还没有业务卡片范例'}
                </strong>
                <p>
                  A2UI 支持智能体自由动态拼装卡片；针对订单、审批、经营看板等高频业务，你可以保存 Few-Shot 范例供 Agent 挂载，兼顾动态灵活性与品牌一致性。
                </p>
                <div className="a2ui-empty-actions">
                  {items.length > 0 ? (
                    <Button
                      onClick={() => {
                        setSearch('');
                        setCategory('all');
                      }}
                    >
                      清除筛选
                    </Button>
                  ) : (
                    <>
                      <Button
                        variant="default"
                        onClick={() => {
                          setError('');
                          setCreating(true);
                        }}
                      >
                        <Sparkles />
                        用 AI 从业务 JSON 生成
                      </Button>
                      <Button
                        disabled={busy}
                        onClick={() => void handleImportPresets()}
                      >
                        <Download />
                        一键导入 3 套官方业务范例
                      </Button>
                    </>
                  )}
                </div>
              </div>
            ) : (
              <div className="a2ui-guide-grid">
                {filteredCards.map((item) => (
                  <article className="a2ui-guide-card" key={item.id}>
                    <div className="a2ui-guide-preview">
                      <A2uiSurfaceBlock
                        messages={parseA2uiMessages(item.document.a2uiJsonl)}
                        themeSettings={activeSettings}
                      />
                    </div>
                    <div className="a2ui-guide-meta">
                      <header>
                        <h2>{item.document.name}</h2>
                        <span className="studio-status">
                          {A2UI_CARD_CATEGORY_LABELS[item.document.category]}
                        </span>
                      </header>
                      <p>{item.document.description}</p>
                      <div className="a2ui-guide-submeta">
                        <span>修订 v{item.revision}</span>
                        <span>更新于 {formatDate(item.updatedAt)}</span>
                      </div>
                      <footer>
                        <Button
                          variant="ghost"
                          onClick={() =>
                            onHref(`/cards/edit?id=${encodeURIComponent(item.id)}`)
                          }
                        >
                          <Pencil />
                          编辑 / AI 调整
                        </Button>
                        <Tooltip content="复制范例">
                          <Button
                            variant="ghost"
                            size="icon"
                            aria-label={`复制 ${item.document.name}`}
                            disabled={busy}
                            onClick={() => void handleDuplicateCard(item)}
                          >
                            <Copy />
                          </Button>
                        </Tooltip>
                        <Tooltip content="删除范例">
                          <Button
                            variant="ghost"
                            size="icon"
                            aria-label={`删除 ${item.document.name}`}
                            disabled={busy}
                            onClick={() => void handleDeleteCard(item)}
                          >
                            <Trash2 />
                          </Button>
                        </Tooltip>
                      </footer>
                    </div>
                  </article>
                ))}
              </div>
            )}
          </>
        )}

        {tab === 'theme' && (
          <div className="a2ui-workbench">
            <div className="a2ui-editor-form">
              <section className="a2ui-panel">
                <h3>空间视觉主题（实时作用于工作台与所有 A2UI 卡片）</h3>
                <Field label="品牌主色">
                  <div className="a2ui-color-row">
                    {BRAND_COLORS.map((swatch) => (
                      <button
                        key={swatch.hex}
                        type="button"
                        className="a2ui-color-swatch"
                        aria-pressed={
                          themeDraft.primaryColor.toLowerCase() === swatch.hex
                        }
                        onClick={() => updateTheme({ primaryColor: swatch.hex })}
                      >
                        <span style={{ background: swatch.hex }} />
                        {swatch.label}
                      </button>
                    ))}
                    <Input
                      aria-label="自定义十六进制主题色"
                      className="a2ui-hex-input"
                      maxLength={7}
                      value={themeDraft.primaryColor}
                      onChange={(event) =>
                        updateTheme({ primaryColor: event.target.value })
                      }
                    />
                  </div>
                </Field>
                <div className="a2ui-form-row">
                  <Field label="卡片圆角风格">
                    <Select
                      aria-label="卡片圆角风格"
                      value={themeDraft.borderRadius}
                      onValueChange={(value) =>
                        updateTheme({
                          borderRadius: value as A2uiWorkspaceSettings['borderRadius'],
                        })
                      }
                    >
                      <option value="sm">紧凑直角（8px）</option>
                      <option value="md">标准圆角（12px）</option>
                      <option value="lg">柔和圆角（16px）</option>
                    </Select>
                  </Field>
                  <Field label="信息排版密度">
                    <Select
                      aria-label="信息排版密度"
                      value={themeDraft.density}
                      onValueChange={(value) =>
                        updateTheme({
                          density: value as A2uiWorkspaceSettings['density'],
                        })
                      }
                    >
                      <option value="comfortable">舒适（推荐）</option>
                      <option value="compact">紧凑（高密度业务数据）</option>
                    </Select>
                  </Field>
                </div>
              </section>

              <section className="a2ui-panel">
                <header className="a2ui-panel__head">
                  <div>
                    <h3>
                      <ShieldCheck aria-hidden="true" />
                      官方 Basic Catalog 组件白名单（已允许 {themeDraft.allowedComponents.length} / {A2UI_BASIC_CATALOG_ENTRIES.length}）
                    </h3>
                    <small>
                      保存后编译 Agent 时只向模型暴露勾选的组件，禁用的组件（如音视频或滑块）不会被动态拼装。
                    </small>
                  </div>
                </header>
                {(['layout', 'content', 'input'] as const).map((group) => (
                  <div key={group} className="a2ui-whitelist-group">
                    <h4>{COMPONENT_CATEGORY_LABELS[group]}</h4>
                    <div className="a2ui-whitelist-grid">
                      {A2UI_BASIC_CATALOG_ENTRIES.filter(
                        (entry) => entry.category === group
                      ).map((entry) => {
                        const locked = (
                          A2UI_REQUIRED_COMPONENTS as readonly string[]
                        ).includes(entry.name);
                        const enabled = themeDraft.allowedComponents.includes(
                          entry.name
                        );
                        return (
                          <label
                            key={entry.name}
                            className={`a2ui-whitelist-item${enabled ? ' is-on' : ''}`}
                          >
                            <input
                              type="checkbox"
                              checked={enabled}
                              disabled={locked}
                              onChange={() => toggleComponent(entry.name)}
                            />
                            <div>
                              <strong>
                                <code>{entry.name}</code> · {entry.label}
                                {locked && <em>核心必选</em>}
                              </strong>
                              <small>{entry.summary}</small>
                            </div>
                          </label>
                        );
                      })}
                    </div>
                  </div>
                ))}
              </section>
            </div>

            <aside className="a2ui-workbench-preview">
              <div className="studio-preview-chrome">
                <span />
                <span />
                <span />
              </div>
              <header>
                <strong>主题实时效果预览</strong>
                <span className="studio-status">
                  {themeDirty ? '待保存草稿' : '当前生效主题'}
                </span>
              </header>
              <div className="a2ui-preview-canvas">
                <A2uiSurfaceBlock
                  messages={parseA2uiMessages(A2UI_DEMO_PRESETS[0].jsonl)}
                  themeSettings={themeDraft}
                />
              </div>
            </aside>
          </div>
        )}

        {tab === 'agents' && (
          <section className="a2ui-panel">
            <header className="a2ui-panel__head">
              <div>
                <h3>当前空间智能体（前往编排开启 A2UI 或挂载范例）</h3>
                <small>
                  每个智能体成员都可独立开关 A2UI，并按需挂载本页保存的业务卡片范例；未开启时工具返回的数据仍由智能体正常用文字描述。
                </small>
              </div>
              <Button variant="default" onClick={() => onHref('/agents')}>
                打开 Agent 操场
              </Button>
            </header>
            {appsQuery.isPending ? (
              <div className="studio-loading" role="status">
                正在读取智能体列表…
              </div>
            ) : appsQuery.isError ? (
              <StudioQueryError
                error={appsQuery.error}
                retry={() => void appsQuery.refetch()}
              />
            ) : !appsQuery.data?.items.length ? (
              <div className="studio-empty-inline">
                <strong>当前空间还没有智能体</strong>
                <Button onClick={() => onHref('/agents/new')}>创建智能体</Button>
              </div>
            ) : (
              <div className="a2ui-agent-list">
                {appsQuery.data.items.map((app) => (
                  <article key={app.id} className="a2ui-agent-row">
                    <div>
                      <strong>{app.name}</strong>
                      <small>{app.goal || '未填写应用目标'}</small>
                    </div>
                    <div className="a2ui-agent-row__actions">
                      <Button
                        variant="ghost"
                        onClick={() =>
                          onHref(
                            `/agents/member?application=${encodeURIComponent(app.id)}`
                          )
                        }
                      >
                        配置 A2UI 开关与范例
                        <ArrowUpRight />
                      </Button>
                      <Button
                        variant="ghost"
                        onClick={() =>
                          onHref(
                            `/agents/chat?application=${encodeURIComponent(app.id)}`
                          )
                        }
                      >
                        前往调试
                      </Button>
                    </div>
                  </article>
                ))}
              </div>
            )}
          </section>
        )}
      </div>
    </section>
  );
}
