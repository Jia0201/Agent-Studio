import { useEffect, useState, type ReactNode } from 'react';
import {
  Activity,
  AlertCircle,
  ArrowLeft,
  ArrowUpRight,
  Bot,
  Check,
  CheckCircle2,
  Copy,
  ExternalLink,
  History,
  Info,
  LayoutTemplate,
  MessageSquare,
  MessageSquarePlus,
  PanelLeftClose,
  PanelLeftOpen,
  Pencil,
  Plus,
  RefreshCw,
  Save,
  Search,
  SlidersHorizontal,
  X,
} from 'lucide-react';
import {
  Button,
  Dialog,
  DialogContent,
  DialogDescription,
  DialogTitle,
  Input,
  Tooltip,
} from '@/shared/ui';
import { formatDate } from '@/shared/api/client';
import { runStatusLabels } from '@/features/studio/contracts';
import { homeStyleLabels } from './HomeThumbnail';
import {
  experienceStatus,
  type AgentChoice,
  type ExperienceDetail,
  type ExperienceDraft,
  type HomeChoice,
  type PreviewRun,
  type PreviewSession,
} from './types';

export type PreviewBinding = {
  homeId: string;
  applicationId: string;
  homeVersionId?: string;
  applicationVersionId?: string;
  experienceVersion?: string;
  homeName?: string;
};

export function measuredDuration(run?: PreviewRun) {
  if (!run) return null;
  const start = run.startedAt ? Date.parse(run.startedAt) : NaN;
  const end = run.completedAt ? Date.parse(run.completedAt) : NaN;
  if (Number.isFinite(start) && Number.isFinite(end) && end >= start) {
    return { ms: end - start, basis: '执行开始至结束' };
  }
  if (
    run.durationMs != null &&
    Number.isFinite(run.durationMs) &&
    run.durationMs >= 0
  ) {
    return { ms: run.durationMs, basis: '服务记录，起止时间未采集' };
  }
  return null;
}

const formatDuration = (value?: number | null) =>
  value != null && Number.isFinite(value) && value >= 0
    ? value >= 1000
      ? `${(value / 1000).toFixed(2)} s`
      : `${Math.round(value)} ms`
    : '未采集';

export function ExperienceWorkspace({
  detail,
  draft,
  homes,
  agents,
  dirty,
  saving,
  error,
  notice,
  historyOpen,
  onHistoryOpen,
  sessions,
  sessionsLoading,
  sessionsError,
  sessionId,
  runs,
  runId,
  onRun,
  onChange,
  onSave,
  onBack,
  onPublish,
  onHome,
  onManageHomes,
  onNewSession,
  onSelectSession,
  onRefresh,
  onReconnect,
  commandPending,
  previewBinding,
  previewReady,
  previewReason,
  phone,
  onOpenH5,
  onDebug,
  locked = false,
  uncertainSave = false,
}: {
  detail: ExperienceDetail;
  draft: ExperienceDraft;
  homes: HomeChoice[];
  agents: AgentChoice[];
  dirty: boolean;
  saving: boolean;
  error?: string;
  notice?: string;
  historyOpen: boolean;
  onHistoryOpen: (open: boolean) => void;
  sessions: PreviewSession[];
  sessionsLoading: boolean;
  sessionsError?: string;
  sessionId: string;
  runs: PreviewRun[];
  runId: string;
  onRun: (id: string) => void;
  onChange: (draft: ExperienceDraft) => void;
  onSave: () => void;
  onBack: () => void;
  onPublish: () => void;
  onHome: () => void;
  onManageHomes?: () => void;
  onNewSession: () => void;
  onSelectSession: (id: string) => void;
  onRefresh: () => void;
  onReconnect?: () => void;
  commandPending: boolean;
  previewBinding?: PreviewBinding;
  previewReady: boolean;
  previewReason?: string;
  phone: ReactNode;
  onOpenH5: () => void;
  onDebug: (run: PreviewRun) => void;
  locked?: boolean;
  uncertainSave?: boolean;
}) {
  const [editName, setEditName] = useState(false);
  const [nameBeforeEdit, setNameBeforeEdit] = useState(draft.name);
  const [agentOpen, setAgentOpen] = useState(false);
  const [agentSearch, setAgentSearch] = useState('');
  const [agentId, setAgentId] = useState(draft.applicationId);
  const [copiedSession, setCopiedSession] = useState(false);

  useEffect(() => {
    if (agentOpen) {
      setAgentId(draft.applicationId);
      setAgentSearch('');
    }
  }, [agentOpen, draft.applicationId]);

  useEffect(() => {
    if (!copiedSession) return;
    const timer = setTimeout(() => setCopiedSession(false), 1800);
    return () => clearTimeout(timer);
  }, [copiedSession]);

  const binding = previewBinding ?? {
    homeId: draft.homeId,
    applicationId: draft.applicationId,
  };
  const activeAgent = agents.find((item) => item.id === binding.applicationId);
  const activeHome = homes.find((item) => item.id === binding.homeId);
  const draftHome = homes.find((item) => item.id === draft.homeId);
  const draftAgent = agents.find((item) => item.id === draft.applicationId);
  const run = runs.find((item) => item.id === runId) ?? runs.at(-1);
  const elapsed = measuredDuration(run);
  const homeChanged = Boolean(previewBinding) && binding.homeId !== draft.homeId;
  const agentChanged =
    Boolean(previewBinding) && binding.applicationId !== draft.applicationId;
  const bindingChanged = homeChanged || agentChanged;

  const statusText =
    detail.experience.status === 'published' &&
    (detail.publication?.version ?? detail.experience.publishedVersion)
      ? `${experienceStatus[detail.experience.status]} v${detail.publication?.version ?? detail.experience.publishedVersion}`
      : experienceStatus[detail.experience.status];

  const filteredAgents = agents.filter((item) =>
    `${item.name} ${item.goal}`
      .toLowerCase()
      .includes(agentSearch.trim().toLowerCase())
  );

  const startRename = () => {
    if (saving || locked) return;
    setNameBeforeEdit(draft.name);
    setEditName(true);
  };

  const copySessionId = async () => {
    if (!sessionId) return;
    try {
      await navigator.clipboard.writeText(sessionId);
      setCopiedSession(true);
    } catch {
      // Clipboard may be unavailable in restricted contexts.
    }
  };

  return (
    <section className="ex-detail" aria-label="智能体验工作台">
      <header className="ex-toolbar ex-detail-toolbar">
        <Button variant="ghost" onClick={onBack}>
          <ArrowLeft />
          返回
        </Button>
        <span className="ex-toolbar-divider" aria-hidden="true" />

        <div className="ex-title-group">
          {editName ? (
            <Input
              aria-label="编辑体验名称"
              disabled={saving || locked}
              className="ex-name-input"
              maxLength={80}
              value={draft.name}
              autoFocus
              onChange={(event) =>
                onChange({ ...draft, name: event.target.value })
              }
              onBlur={() => setEditName(false)}
              onKeyDown={(event) => {
                if (event.key === 'Enter') {
                  setEditName(false);
                } else if (event.key === 'Escape') {
                  onChange({ ...draft, name: nameBeforeEdit });
                  setEditName(false);
                }
              }}
            />
          ) : (
            <Tooltip content="点击修改体验名称">
              <button
                type="button"
                className="ex-title-button"
                aria-label="修改体验名称"
                disabled={saving || locked}
                onClick={startRename}
              >
                <span title={draft.name}>{draft.name || '未命名体验'}</span>
                <Pencil />
              </button>
            </Tooltip>
          )}
          <span className={`ex-status ex-status--${detail.experience.status}`}>
            {statusText}
          </span>
          {dirty && <span className="ex-status ex-status--dirty">未保存</span>}
        </div>

        <span className="studio-toolbar-spacer" />

        <div className="ex-toolbar-actions">
          <Tooltip content={historyOpen ? '折叠对话记录' : '展开对话记录'}>
            <Button
              variant="ghost"
              aria-label={historyOpen ? '折叠对话记录' : '展开对话记录'}
              aria-pressed={historyOpen}
              onClick={() => onHistoryOpen(!historyOpen)}
            >
              {historyOpen ? <PanelLeftClose /> : <PanelLeftOpen />}
              <span>记录</span>
              {sessions.length > 0 && (
                <span className="ex-count-badge">{sessions.length}</span>
              )}
            </Button>
          </Tooltip>
          <Button
            disabled={commandPending || !previewReady}
            onClick={onNewSession}
          >
            <MessageSquarePlus />
            新建对话
          </Button>
          <Button disabled={!previewReady} onClick={onOpenH5}>
            <ExternalLink />
            浏览器打开
          </Button>
          <Button
            loading={saving}
            loadingLabel="保存中…"
            disabled={saving || (!dirty && !uncertainSave)}
            onClick={onSave}
          >
            <Save />
            {saving ? '保存中…' : uncertainSave ? '核对原保存' : '保存草稿'}
          </Button>
          <Button
            variant="default"
            disabled={saving || locked}
            onClick={onPublish}
          >
            <ArrowUpRight />
            发布
          </Button>
        </div>
      </header>

      {(error || notice) && (
        <div
          className={
            error ? 'ex-inline-message ex-error' : 'ex-inline-message'
          }
          role={error ? 'alert' : 'status'}
        >
          {error ? <AlertCircle /> : <CheckCircle2 />}
          <span>{error || notice}</span>
        </div>
      )}

      <div
        className={`ex-workspace${historyOpen ? '' : ' ex-history-collapsed'}`}
      >
        {/* 左栏：历史对话记录 */}
        <aside
          className="ex-history"
          hidden={!historyOpen}
          aria-label="当前体验对话记录"
        >
          <header className="ex-history-head">
            <strong>
              <History />
              <span>对话记录</span>
              {sessions.length > 0 && (
                <span className="ex-count-badge">{sessions.length}</span>
              )}
            </strong>
            <div className="ex-history-head-actions">
              <Tooltip content="刷新对话记录">
                <Button
                  size="icon"
                  variant="ghost"
                  aria-label="刷新对话记录"
                  onClick={onRefresh}
                >
                  <RefreshCw />
                </Button>
              </Tooltip>
              <Tooltip content="新建预览对话">
                <Button
                  size="icon"
                  variant="ghost"
                  aria-label="新建预览对话"
                  disabled={commandPending || !previewReady}
                  onClick={onNewSession}
                >
                  <Plus />
                </Button>
              </Tooltip>
            </div>
          </header>

          <div className="ex-history-scroll">
            {sessionsLoading ? (
              <div className="ex-history-empty" role="status">
                <span>正在读取会话…</span>
              </div>
            ) : sessionsError ? (
              <div className="ex-history-empty" role="alert">
                <span>{sessionsError}</span>
                <Button size="sm" onClick={onRefresh}>
                  重新读取
                </Button>
              </div>
            ) : sessions.length ? (
              sessions.map((item) => (
                <button
                  key={item.sessionId}
                  type="button"
                  className="ex-history-item"
                  aria-pressed={item.sessionId === sessionId}
                  disabled={commandPending}
                  onClick={() => onSelectSession(item.sessionId)}
                >
                  <strong className="ex-history-item-title">
                    {item.title || `会话 ${item.sessionId.slice(0, 8)}`}
                  </strong>
                  <span className="ex-history-item-meta">
                    <time dateTime={item.createdAt}>
                      {formatDate(item.createdAt)}
                    </time>
                    {item.experienceVersion && (
                      <span className="ex-history-version">
                        v{item.experienceVersion}
                      </span>
                    )}
                  </span>
                </button>
              ))
            ) : (
              <div className="ex-history-empty">
                <MessageSquare />
                <span>暂无预览对话记录</span>
              </div>
            )}
          </div>
        </aside>

        {/* 中栏：真实 H5 手机舞台 */}
        <section className="ex-phone-column" aria-label="真实 H5 预览">
          <header className="ex-phone-stage-bar">
            <span className="ex-stage-indicator">
              <span
                className={`ex-conn-dot${
                  previewReady
                    ? ' ex-conn-dot--ready'
                    : previewReason
                      ? ' ex-conn-dot--warn'
                      : ''
                }`}
                aria-hidden="true"
              />
              <span>
                {previewReady
                  ? '手机预览已连接'
                  : previewReason
                    ? '预览未就绪'
                    : '正在连接预览'}
              </span>
            </span>
            <span className="ex-stage-meta">
              <span>393 × 852</span>
              {onReconnect && (
                <Tooltip content="重新连接 H5 预览">
                  <Button
                    size="icon"
                    variant="ghost"
                    aria-label="重新连接 H5 预览"
                    onClick={onReconnect}
                  >
                    <RefreshCw />
                  </Button>
                </Tooltip>
              )}
            </span>
          </header>

          <div className="ex-phone-stage">{phone}</div>

          {bindingChanged && (
            <div className="ex-binding-banner" role="status">
              <span>
                <Info />
                <span>
                  首页或智能体已调整，当前会话保持原版本，新建对话后生效。
                </span>
              </span>
              <Button
                disabled={commandPending || !previewReady}
                onClick={onNewSession}
              >
                新建对话体验
              </Button>
            </div>
          )}
        </section>

        {/* 右栏：体验绑定配置 + 实时耗时与请求列表 */}
        <aside className="ex-information" aria-label="体验配置与运行耗时">
          <div className="ex-information-scroll">
            {/* 卡片 1：体验绑定（首页 + 智能体统一操作入口） */}
            <section className="ex-panel-card">
              <header className="ex-panel-card-head">
                <h3>
                  <SlidersHorizontal />
                  <span>体验配置</span>
                </h3>
                <div className="ex-panel-card-head-actions">
                  {onManageHomes && (
                    <Button variant="ghost" onClick={onManageHomes}>
                      管理首页
                    </Button>
                  )}
                </div>
              </header>

              <div className="ex-binding-grid">
                <div className="ex-binding-slot">
                  <div className="ex-binding-slot-top">
                    <span className="ex-binding-slot-label">
                      <LayoutTemplate />
                      <span>对话首页</span>
                    </span>
                    <button
                      type="button"
                      className="ex-binding-change-btn"
                      disabled={saving || locked}
                      onClick={onHome}
                    >
                      选择首页
                    </button>
                  </div>
                  <strong
                    className="ex-binding-slot-name"
                    title={draftHome?.document.name ?? '未选择'}
                  >
                    {draftHome?.document.name ?? '未选择首页'}
                  </strong>
                  <span className="ex-binding-slot-sub">
                    {draftHome
                      ? `${homeStyleLabels[draftHome.document.style]} · ${draftHome.available ? '已发布' : '未发布'}`
                      : '首页信息未返回'}
                  </span>
                  {homeChanged && (
                    <span className="ex-binding-pending-tag">
                      待新对话生效
                    </span>
                  )}
                </div>

                <div className="ex-binding-slot">
                  <div className="ex-binding-slot-top">
                    <span className="ex-binding-slot-label">
                      <Bot />
                      <span>绑定智能体</span>
                    </span>
                    <button
                      type="button"
                      className="ex-binding-change-btn"
                      disabled={saving || locked}
                      onClick={() => setAgentOpen(true)}
                    >
                      更换智能体
                    </button>
                  </div>
                  <strong
                    className="ex-binding-slot-name"
                    title={draftAgent?.name ?? '未选择'}
                  >
                    {draftAgent?.name ?? '智能体信息未返回'}
                  </strong>
                  <span className="ex-binding-slot-sub">
                    {draftAgent?.goal || '未提供简介'}
                  </span>
                  {agentChanged && (
                    <span className="ex-binding-pending-tag">
                      待新对话生效
                    </span>
                  )}
                </div>
              </div>

              <dl className="ex-facts-grid">
                <div className="ex-fact-item">
                  <dt>当前配置版本</dt>
                  <dd className="ex-mono">
                    {run?.configurationVersion ??
                      binding.applicationVersionId ??
                      '未采集'}
                  </dd>
                </div>
                <div className="ex-fact-item">
                  <dt>Session</dt>
                  <dd>
                    <span className="ex-mono" title={sessionId || undefined}>
                      {sessionId ? `${sessionId.slice(0, 12)}…` : '尚未创建'}
                    </span>
                    {sessionId && (
                      <Tooltip
                        content={
                          copiedSession ? '已复制 Session ID' : '复制 Session ID'
                        }
                      >
                        <button
                          type="button"
                          className="ex-copy-mini"
                          aria-label="复制 Session ID"
                          onClick={() => void copySessionId()}
                        >
                          {copiedSession ? <Check /> : <Copy />}
                        </button>
                      </Tooltip>
                    )}
                  </dd>
                </div>
                {bindingChanged && (
                  <>
                    <div className="ex-fact-item">
                      <dt>当前会话固定首页</dt>
                      <dd
                        title={
                          binding.homeName ??
                          activeHome?.document.name ??
                          '未返回'
                        }
                      >
                        {binding.homeName ??
                          activeHome?.document.name ??
                          '首页信息未返回'}
                      </dd>
                    </div>
                    <div className="ex-fact-item">
                      <dt>当前会话固定智能体</dt>
                      <dd title={activeAgent?.name ?? '未返回'}>
                        {activeAgent?.name ?? '智能体信息未返回'}
                      </dd>
                    </div>
                  </>
                )}
              </dl>

              {previewReason && (
                <p className="studio-inline-alert" role="status">
                  {previewReason}
                </p>
              )}
            </section>

            {/* 卡片 2：当前对话耗时与各次请求（合并为统一观测面板） */}
            <section className="ex-panel-card">
              <header className="ex-panel-card-head">
                <h3>
                  <Activity />
                  <span>当前对话耗时</span>
                  {runs.length > 0 && (
                    <span className="ex-count-badge">{runs.length}</span>
                  )}
                </h3>
                <div className="ex-panel-card-head-actions">
                  {run && (
                    <span
                      className={`studio-status studio-status--${run.status}`}
                    >
                      {runStatusLabels[run.status] ?? run.status}
                    </span>
                  )}
                  <Tooltip content="刷新会话与运行记录">
                    <Button
                      variant="ghost"
                      size="icon"
                      aria-label="刷新预览记录"
                      onClick={onRefresh}
                    >
                      <RefreshCw />
                    </Button>
                  </Tooltip>
                  {run && (
                    <Button
                      disabled={
                        !run.id || !run.sessionId || !run.applicationId
                      }
                      onClick={() => onDebug(run)}
                    >
                      查看完整链路
                      <ArrowUpRight />
                    </Button>
                  )}
                </div>
              </header>

              {commandPending && (
                <p className="ex-muted" role="status">
                  正在切换会话…
                </p>
              )}

              {run ? (
                <>
                  <div className="ex-metrics-grid">
                    <div className="ex-metric-box">
                      <span>总耗时</span>
                      <strong>
                        {elapsed ? formatDuration(elapsed.ms) : '未采集'}
                      </strong>
                    </div>
                    <div className="ex-metric-box">
                      <span>模型耗时</span>
                      <strong>{formatDuration(run.modelDurationMs)}</strong>
                    </div>
                    <div className="ex-metric-box">
                      <span>工具耗时</span>
                      <strong>{formatDuration(run.toolDurationMs)}</strong>
                    </div>
                  </div>

                  <div className="ex-run-prompt">{run.input}</div>

                  <dl className="ex-facts-grid">
                    <div className="ex-fact-item">
                      <dt>开始时间</dt>
                      <dd>
                        {run.startedAt ? formatDate(run.startedAt) : '未采集'}
                      </dd>
                    </div>
                    <div className="ex-fact-item">
                      <dt>结束时间</dt>
                      <dd>
                        {run.completedAt
                          ? formatDate(run.completedAt)
                          : '未采集'}
                      </dd>
                    </div>
                  </dl>

                  {elapsed && (
                    <span className="ex-timing-basis">
                      计时口径：{elapsed.basis}
                    </span>
                  )}

                  {runs.length > 0 && (
                    <div className="ex-runs-sub">
                      <div className="ex-runs-sub-head">
                        <span>各次请求</span>
                        <span className="ex-muted">{runs.length} 条</span>
                      </div>
                      <div className="ex-run-list">
                        {runs.map((item) => (
                          <button
                            key={item.id}
                            type="button"
                            className="ex-run-item"
                            aria-pressed={run?.id === item.id}
                            onClick={() => onRun(item.id)}
                          >
                            <span className="ex-run-item-main">
                              <strong>{item.input || '未提供输入内容'}</strong>
                              <small>
                                {runStatusLabels[item.status] ?? item.status}
                                {item.startedAt
                                  ? ` · ${formatDate(item.startedAt)}`
                                  : ''}
                              </small>
                            </span>
                            <span className="ex-run-item-duration">
                              {formatDuration(measuredDuration(item)?.ms)}
                            </span>
                          </button>
                        ))}
                      </div>
                    </div>
                  )}
                </>
              ) : (
                <div className="ex-empty-box">
                  在左侧手机发送消息后，此处将自动展示真实执行耗时、请求列表与完整链路入口。
                </div>
              )}
            </section>
          </div>
        </aside>
      </div>

      {/* 更换智能体弹窗（支持搜索与简介预览） */}
      <Dialog open={agentOpen} onOpenChange={setAgentOpen}>
        <DialogContent className="ex-dialog ex-agent-dialog">
          <header>
            <DialogTitle>更换智能体</DialogTitle>
            <Button
              variant="ghost"
              size="icon"
              aria-label="关闭更换智能体"
              onClick={() => setAgentOpen(false)}
            >
              <X />
            </Button>
          </header>
          <DialogDescription className="ex-agent-picker-intro">
            更换后将更新体验草稿。已有会话仍保持原智能体版本，新组合将在新建对话后生效。
          </DialogDescription>

          <div className="ex-picker-tools">
            <label className="studio-search-field">
              <Search />
              <Input
                aria-label="搜索体验智能体"
                placeholder="搜索已发布智能体名称或简介…"
                value={agentSearch}
                onChange={(event) => setAgentSearch(event.target.value)}
              />
            </label>
          </div>

          <div className="ex-agent-picker-body">
            <div className="ex-agent-picker-list" role="listbox" aria-label="可选智能体">
              {filteredAgents.length ? (
                filteredAgents.map((item) => (
                  <button
                    key={item.id}
                    type="button"
                    className="ex-agent-choice"
                    aria-pressed={agentId === item.id}
                    disabled={!item.available}
                    onClick={() => setAgentId(item.id)}
                  >
                    <span className="ex-agent-choice-icon" aria-hidden="true">
                      <Bot />
                    </span>
                    <span className="ex-agent-choice-copy">
                      <strong>{item.name}</strong>
                      <p>{item.goal || '未提供智能体介绍'}</p>
                    </span>
                    {agentId === item.id && (
                      <Check className="ex-agent-choice-check" />
                    )}
                  </button>
                ))
              ) : (
                <div className="ex-empty-box">
                  {agentSearch
                    ? '没有匹配的已发布智能体'
                    : '暂无已发布智能体，请先在 Agent 操场发布应用。'}
                </div>
              )}
            </div>
          </div>

          <footer>
            <span className="studio-toolbar-spacer" />
            <Button onClick={() => setAgentOpen(false)}>取消</Button>
            <Button
              variant="default"
              disabled={!agents.find((item) => item.id === agentId)?.available}
              onClick={() => {
                onChange({ ...draft, applicationId: agentId });
                setAgentOpen(false);
              }}
            >
              使用所选智能体
            </Button>
          </footer>
        </DialogContent>
      </Dialog>
    </section>
  );
}
