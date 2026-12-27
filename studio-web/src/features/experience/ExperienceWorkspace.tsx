import { useEffect, useId, useLayoutEffect, useRef, useState, type ReactNode } from 'react';
import {
  AlertCircle,
  ArrowLeft,
  ArrowUpRight,
  Bot,
  Check,
  CheckCircle2,
  ExternalLink,
  History,
  Info,
  LayoutTemplate,
  MessageSquare,
  MessageSquarePlus,
  PanelLeftClose,
  PanelLeftOpen,
  Pencil,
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
  StudioQueryError,
  Tooltip,
} from '@/shared/ui';
import { formatDate } from '@/shared/api/client';
import { DirectoryPagination } from '@/shared/ui/DirectoryPagination';
import { PreviewExecution } from './PreviewExecution';
import type { PreviewHistory } from './hooks/usePreviewHistory';
import { homeStyleLabels } from './HomeThumbnail';
import {
  experienceStatus,
  type AgentChoice,
  type ExperienceDetail,
  type ExperienceDraft,
  type HomeChoice,
  type PreviewRun,
} from './types';

export type PreviewBinding = {
  homeId: string;
  applicationId: string;
};

export function ExperienceWorkspace({
  detail,
  draft,
  homes,
  agents,
  agentsPending,
  retryAgents,
  dirty,
  saving,
  error,
  notice,
  historyOpen,
  onHistoryOpen,
  history,
  executionError,
  executionLoading,
  executionStatus,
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
  commandPending,
  previewBinding,
  previewReady,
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
  agentsPending?: boolean;
  retryAgents?: () => void;
  dirty: boolean;
  saving: boolean;
  error?: string;
  notice?: string;
  historyOpen: boolean;
  onHistoryOpen: (open: boolean) => void;
  history: PreviewHistory;
  executionError?: string;
  executionLoading?: boolean;
  executionStatus?: string;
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
  commandPending: boolean;
  previewBinding?: PreviewBinding;
  previewReady: boolean;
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
  const historyId = useId();
  const historyToggle = useRef<HTMLButtonElement>(null);
  const previousHistoryOpen = useRef(historyOpen);

  // The toggle moves between the history header and the preview when the panel closes.
  useLayoutEffect(() => {
    if (previousHistoryOpen.current === historyOpen) return;
    previousHistoryOpen.current = historyOpen;
    historyToggle.current?.focus({ preventScroll: true });
  }, [historyOpen]);

  useEffect(() => {
    if (agentOpen) {
      setAgentId(draft.applicationId);
      setAgentSearch('');
    }
  }, [agentOpen, draft.applicationId]);

  const binding = previewBinding ?? {
    homeId: draft.homeId,
    applicationId: draft.applicationId,
  };
  const draftHome = homes.find((item) => item.id === draft.homeId);
  const draftAgent = agents.find((item) => item.id === draft.applicationId);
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
          id={historyId}
          className="ex-history"
          inert={!historyOpen}
          aria-hidden={!historyOpen}
          aria-label="当前体验对话记录"
        >
          <header className="ex-history-head">
            <strong>
              <History />
              <span>对话记录</span>
            </strong>
            <Button ref={historyOpen ? historyToggle : null} size="icon" variant="ghost"
              aria-label="折叠对话记录" aria-controls={historyId}
              aria-expanded={historyOpen} onClick={() => onHistoryOpen(false)}>
              <PanelLeftClose />
            </Button>
          </header>

          <div className="ex-history-scroll" key={history.page + '-' + history.pageSize}>
            {history.denied ? (
              <div className="ex-history-empty" role="alert">无权查看对话记录</div>
            ) : history.error ? (
              <StudioQueryError error={history.error} retry={history.retry} busy={history.loading} label="重新读取" />
            ) : history.loading && !history.items.length ? (
              <div className="ex-history-empty" role="status">正在读取对话…</div>
            ) : history.items.length ? (
              history.items.map((item, index) => (
                <button
                  key={item.sessionId}
                  type="button"
                  className="ex-history-item"
                  aria-pressed={item.sessionId === sessionId}
                  disabled={commandPending || !previewReady}
                  onClick={() => onSelectSession(item.sessionId)}
                >
                  <strong className="ex-history-item-title">
                    对话 {history.total - (history.page - 1) * history.pageSize - index}
                  </strong>
                  <time className="ex-history-item-meta" dateTime={item.createdAt}>
                    {formatDate(item.createdAt)}
                  </time>
                </button>
              ))
            ) : (
              <div className="ex-history-empty">
                <MessageSquare />
                <span>暂无对话记录</span>
              </div>
            )}
          </div>
          {!history.denied && (
            <DirectoryPagination label="对话记录" page={history.page} pageSize={history.pageSize}
              total={history.total} loading={history.loading} error={history.error}
              onPage={history.onPage} onPageSize={history.onPageSize} />
          )}
        </aside>

        {/* 中栏：真实 H5 手机舞台 */}
        <section className="ex-phone-column" aria-label="真实 H5 预览">
          {!historyOpen && (
            <div className="ex-phone-stage-bar">
              <Button ref={historyToggle} size="icon" variant="ghost"
                aria-label="展开对话记录" aria-controls={historyId}
                aria-expanded={historyOpen} onClick={() => onHistoryOpen(true)}>
                <PanelLeftOpen />
              </Button>
            </div>
          )}
          <div className="ex-phone-stage">{phone}</div>

          {bindingChanged && (
            <div className="ex-binding-banner" role="status">
              <span>
                <Info />
                <span>
                  新建对话后使用新的首页或智能体。
                </span>
              </span>
            </div>
          )}
        </section>

        {/* 右栏：体验配置与当前轮执行过程 */}
        <aside className="ex-information" aria-label="体验配置与执行过程">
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
                      disabled={saving || locked || agentsPending}
                      onClick={retryAgents ?? (() => setAgentOpen(true))}
                    >
                      {retryAgents ? '重新读取' : '更换智能体'}
                    </button>
                  </div>
                  <strong
                    className="ex-binding-slot-name"
                    title={draftAgent?.name}
                  >
                    {agentsPending ? <span className="ex-loading-line" role="status" aria-label="正在读取智能体" />
                      : draftAgent?.name ?? '智能体信息未返回'}
                  </strong>
                  {agentChanged && (
                    <span className="ex-binding-pending-tag">
                      待新对话生效
                    </span>
                  )}
                </div>
              </div>
            </section>
            <PreviewExecution
              sessionId={sessionId}
              runs={runs}
              runId={runId}
              loading={commandPending || executionLoading}
              status={executionStatus}
              error={executionError}
              onRetry={onRefresh}
              onRun={onRun}
              onDebug={onDebug}
            />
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
            更换后将更新体验草稿。新建对话后即可使用新的首页和应用组合。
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
