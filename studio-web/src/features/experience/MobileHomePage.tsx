import { AgentAvatar } from '@/features/agents/components/AgentIconPicker';
import { useEffect, useRef, useState, type ReactNode } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import {
  ArrowLeft,
  ArrowUp,
  ArrowUpRight,
  History,
  Paperclip,
  LayoutTemplate,
  Maximize,
  Menu,
  Pencil,
  Plus,
  Save,
  Search,
  Smartphone,
  Trash2,
  X,
} from 'lucide-react';
import {
  Button,
  Dialog,
  DialogContent,
  DialogDescription,
  DialogTitle,
  ErrorMessage,
  Input,
  Select,
  Tooltip,
} from '@/shared/ui';
import { DirectoryPagination } from '@/shared/ui/DirectoryPagination';
import { mobileHomeSchema } from '@agent-studio/contracts/legacy/agent/design-documents';
import { attachmentsVisible, type MobileHome } from '@agent-studio/contracts/legacy/agent/mobile-home';
import { directoryScope } from './api/directory';
import { HomeConfiguration, mobileStyles } from './HomeConfiguration';
import { MarkdownMessage } from '@/shared/ui/MarkdownMessage';
import { api, errorText, formatDate } from '@/shared/api/client';
import { clientUuid } from '@/shared/lib/uuid';
import { useIconUpload } from '@/shared/lib/useIconUpload';
import {
  studioHref,
  type StudioPageId,
} from '@/router';
import type { AgentMessageView } from '@/features/agents/types';
import { StudioQueryError } from '@/shared/ui';
import { useNavigationGuard } from '@/features/studio/useNavigationGuard';
import {
  customHomeList,
  homeDetail,
  homeList,
  rememberHome,
} from './api/mobileHomeQueries';
import { useDirectoryLocation, usePageBounds } from './hooks/useDirectoryLocation';
import { H5Experience } from './H5Experience';
import { EditorLoading, PreviewCardsLoading } from './ExperienceLoading';
import { HomeCardPreview } from './HomeCardPreview';
import { HomeMark } from './MobileStyleMark';
import { PhoneStatusBar } from './PhoneStatusBar';
import './styles/mobile-home.css';
import './styles/experience-motion.css';

export type MobileHomeRecord = {
  id: string;
  revision: number;
  versionId: string;
  publishedVersionId: string | null;
  builtinTemplateKey?: string | null;
  document: MobileHome;
  createdAt: string;
};

type HomeVersion = MobileHomeRecord & { resourceId: string };

const listKey = ['studio-design-documents', 'mobile_home'];

export { mobileStyles };

function editableHome(document: MobileHome): MobileHome {
  return { ...document, inputsVersion: 1, showAttachments: attachmentsVisible(document) };
}

const blankHome = (
  applicationId: string | null,
  name: string
): MobileHome => ({
  kind: 'mobile_home',
  name,
  applicationId,
  style: 'chatgpt',
  title: '有什么可以帮您？',
  description: '',
  inputPlaceholder: '输入消息',
  questions: [],
  showHistory: true,
  inputsVersion: 1,
  showAttachments: true,
  showVoice: false,
  cardVersionIds: [],
});

export function MobilePhone({
  document,
  preview = false,
  interactive = false,
  messages = [],
  children,
  onQuestion,
  onHistory,
  onNew,
}: {
  document: MobileHome;
  preview?: boolean;
  interactive?: boolean;
  messages?: AgentMessageView[];
  sessionId?: string;
  children?: ReactNode;
  onQuestion?: (question: string) => void;
  onHistory?: () => void;
  onNew?: () => void;
}) {
  const [historyOpen, setHistoryOpen] = useState(false);
  const [input, setInput] = useState('');
  const historyButton = useRef<HTMLButtonElement>(null);
  const closeButton = useRef<HTMLButtonElement>(null);
  const canPreview = preview && interactive;
  const historyVisible = canPreview && document.showHistory && historyOpen;
  const closeHistory = () => {
    setHistoryOpen(false);
    historyButton.current?.focus();
  };
  useEffect(() => {
    if (!document.showHistory) setHistoryOpen(false);
    if (historyVisible) closeButton.current?.focus();
  }, [historyVisible, document.showHistory]);
  return (
    <div
      className={`mh-phone mh-phone--${document.style}${canPreview ? ' mh-phone--editor' : ''}`}
      onKeyDown={event => {
        if (historyVisible && event.key === 'Escape') {
          event.preventDefault();
          event.stopPropagation();
          closeHistory();
        }
      }}
      aria-label={preview ? '首页草稿实时预览' : '已发布手机体验'}
    >
      <PhoneStatusBar />
      <header>
        {document.showHistory ? (
          <Button
            variant="ghost"
            size="icon"
            aria-label="会话记录"
            ref={historyButton}
            aria-expanded={canPreview ? historyVisible : undefined}
            disabled={preview && !interactive}
            onClick={canPreview ? () => setHistoryOpen(true) : onHistory}
          >
            <Menu />
          </Button>
        ) : (
          <span className="mh-phone-icon-space" />
        )}
        <strong className="mh-phone-title">
          {document.name || '未命名首页'}
        </strong>
        <Button
          variant="ghost"
          size="icon"
          aria-label="新建手机会话"
          disabled={preview && !interactive}
          onClick={canPreview ? () => setInput('') : onNew}
        >
          <Plus />
        </Button>
      </header>
      <div className="mh-phone-scroll">
        {messages.length ? (
          messages.map((message) => (
            <article
              key={message.id}
              className={`mh-message mh-message--${message.role}`}
            >
              {message.role === 'assistant' ? (
                <>
                  <strong>
                    <span className="as-message-avatar">
                      <AgentAvatar icon={message.icon} />
                    </span>
                    {message.memberLabel ?? document.name}
                  </strong>
                  <MarkdownMessage text={message.content} />
                </>
              ) : (
                <p>{message.content}</p>
              )}
            </article>
          ))
        ) : (
          <div className="mh-phone-welcome">
            <HomeMark document={document} />
            <h2>{document.title}</h2>
            {document.description && <p>{document.description}</p>}
            <div className="mh-question-list">
              {document.questions.map((question, index) => (
                <button
                  type="button"
                  key={index}
                  disabled={preview && !interactive}
                  onClick={() => canPreview ? setInput(question) : onQuestion?.(question)}
                >
                  <span>{question}</span>
                  <ArrowUpRight />
                </button>
              ))}
            </div>
          </div>
        )}
      </div>
      {children ?? (
        <div className="mh-phone-input-preview">
          {attachmentsVisible(document) && <Paperclip aria-label="添加附件" role="img" />}
          <input aria-label="预览输入框" placeholder={document.inputPlaceholder}
            value={input} readOnly={!canPreview} onChange={event => setInput(event.target.value)} />
          <button type="button" className="mh-preview-send" disabled aria-label="预览发送按钮">
            <ArrowUp />
          </button>
        </div>
      )}
      {canPreview && (
        <div className="mh-phone-history" aria-hidden={!historyVisible} inert={!historyVisible} onClick={event => {
          if (event.target === event.currentTarget) closeHistory();
        }}>
          <section role={historyVisible ? "dialog" : undefined} aria-label="会话记录">
            <header>
              <strong>会话记录</strong>
              <Button ref={closeButton} variant="ghost" size="icon" aria-label="关闭会话记录" onClick={closeHistory}>
                <X />
              </Button>
            </header>
            <p><History aria-hidden="true" />暂无会话记录</p>
          </section>
        </div>
      )}
      <div className="mh-phone-home-indicator" />
    </div>
  );
}

function HomeDialog({
  open,
  title,
  onClose,
  children,
  footer,
}: {
  open: boolean;
  title: string;
  onClose: () => void;
  children: ReactNode;
  footer?: ReactNode;
}) {
  const content = useRef<HTMLDivElement>(null);
  const trigger = useRef<HTMLElement | null>(null);
  return (
    <Dialog
      open={open}
      onOpenChange={(value) => {
        if (!value) onClose();
      }}
    >
      <DialogContent
        ref={content}
        className="mh-dialog"
        onEscapeKeyDown={event => {
          // The phone drawer handles Escape before the enlarged preview closes.
          if (event.target instanceof Element && event.target.closest('.mh-phone-history')) event.preventDefault();
        }}
        onOpenAutoFocus={(event) => {
          event.preventDefault();
          trigger.current =
            document.activeElement instanceof HTMLElement
              ? document.activeElement
              : null;
          (
            content.current?.querySelector<HTMLInputElement>(
              'input:not(:disabled)'
            ) ?? content.current
          )?.focus();
        }}
        onCloseAutoFocus={(event) => {
          event.preventDefault();
          if (trigger.current?.isConnected) trigger.current.focus();
        }}
      >
        <header>
          <DialogTitle>{title}</DialogTitle>
          <Tooltip content="关闭">
            <Button
              aria-label={`关闭${title}`}
              variant="ghost"
              size="icon"
              onClick={onClose}
            >
              <X />
            </Button>
          </Tooltip>
        </header>
        <DialogDescription className="sr-only">{title}</DialogDescription>
        <div className="mh-dialog-body">{children}</div>
        {footer && <footer>{footer}</footer>}
      </DialogContent>
    </Dialog>
  );
}

function HomeEditor({
  record,
  onSaved,
  onRequestDelete,
  onBack,
  deleting = false,
}: {
  record: MobileHomeRecord;
  onSaved: (record: MobileHomeRecord) => void;
  onRequestDelete: (record: MobileHomeRecord) => void;
  onBack: () => void;
  deleting?: boolean;
}) {
  const client = useQueryClient();
  const [draft, setDraft] = useState(() => editableHome(record.document));
  const [saved, setSaved] = useState(draft);
  const [versionsOpen, setVersionsOpen] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [full, setFull] = useState(false);
  const [publish, setPublish] = useState<HomeVersion | null>(null);
  const [questionText, setQuestionText] = useState(
    record.document.questions.join('\n')
  );

  const saveKey = useRef<{ fingerprint: string; key: string } | null>(null);
  const publishKey = useRef('');

  const document = {
    ...draft,
    questions: questionText
      .split('\n')
      .map((value) => value.trim())
      .filter(Boolean),
  };
  const dirty = JSON.stringify(document) !== JSON.stringify(saved);
  const guard = useNavigationGuard(dirty && !deleting);

  const versions = useQuery({
    queryKey: ['studio-home-versions', record.id, ...directoryScope(client)],
    queryFn: ({signal}) =>
      api<{ items: HomeVersion[] }>(`/studio/mobile-homes/${record.id}/versions`, {signal}),
    enabled: versionsOpen,
    staleTime: 30_000,
  });
  const change = <K extends keyof MobileHome>(key: K, value: MobileHome[K]) =>
    setDraft((current) => (busy ? current : { ...current, [key]: value }));
  const iconUpload = useIconUpload(icon => change('iconAssetId', icon.assetId));
  const actionsDisabled = busy || deleting || iconUpload.busy;

  const refresh = async () => {
    await Promise.all([
      client.invalidateQueries({ queryKey: listKey }),
      client.invalidateQueries({ queryKey: ['studio-home-versions', record.id] }),
      client.invalidateQueries({
        queryKey: ['mobile-home-published', record.id],
      }),
    ]);
  };

  const save = async () => {
    const parsed = mobileHomeSchema.safeParse(document);
    if (!parsed.success) {
      setError(
        parsed.error.issues
          .map((issue) => `${issue.path.join('.')}：${issue.message}`)
          .join('；')
      );
      return;
    }
    setBusy(true);
    setError('');
    const fingerprint = JSON.stringify([record.revision, parsed.data]);
    if (saveKey.current?.fingerprint !== fingerprint) {
      saveKey.current = { fingerprint, key: clientUuid() };
    }
    try {
      const updated = await api<MobileHomeRecord>(
        `/studio/design-documents/${record.id}`,
        {
          method: 'PATCH',
          headers: {
            'If-Match': String(record.revision),
            'Idempotency-Key': saveKey.current.key,
          },
          body: JSON.stringify(parsed.data),
        }
      );
      const accepted = editableHome(updated.document);
      setSaved(accepted);
      setDraft(accepted);
      setQuestionText(accepted.questions.join('\n'));
      onSaved(updated);
      await refresh();
    } catch (cause) {
      setError(errorText(cause));
    } finally {
      setBusy(false);
    }
  };

  const publishVersion = async () => {
    if (!publish) return;
    setBusy(true);
    setError('');
    try {
      const updated = await api<MobileHomeRecord>(
        `/studio/mobile-homes/${record.id}/publish`,
        {
          method: 'POST',
          headers: { 'Idempotency-Key': publishKey.current },
          body: JSON.stringify({
            versionId: publish.versionId,
            expectedRevision: record.revision,
          }),
        }
      );
      onSaved(updated);
      setPublish(null);
      await refresh();
    } catch (cause) {
      setError(errorText(cause));
    } finally {
      setBusy(false);
    }
  };

  const selectPublish = (version: HomeVersion) => {
    publishKey.current = clientUuid();
    setVersionsOpen(false);
    setPublish(version);
    setError('');
  };

  const published = !dirty && record.publishedVersionId === record.versionId;
  return (
    <>
      <div className="mh-editor-shell">
        <div className="mh-editor-main">
          <header className="mh-editor-actions">
            <div className="mh-editor-identity">
              <Button variant="ghost" onClick={onBack} disabled={actionsDisabled}>
                <ArrowLeft />返回
              </Button>
              <strong title={draft.name || '未命名首页'}>{draft.name || '未命名首页'}</strong>
              <span className={`studio-status${published ? ' studio-status--succeeded' : ''}`}
                title={dirty ? '有未保存的修改' : undefined}>
                {published ? '已发布' : '草稿'}
              </span>
            </div>
            <div className="mh-editor-tools">
              <Button variant="ghost" disabled={actionsDisabled} onClick={() => setVersionsOpen(true)}>
                <History />版本记录
              </Button>
              <Button
                variant="ghost"
                className="mh-danger-btn"
                disabled={actionsDisabled}
                onClick={() => onRequestDelete(record)}
              >
                <Trash2 />
                删除
              </Button>
              <Button
                loading={busy && !publish}
                loadingLabel="保存中…"
                disabled={actionsDisabled || !dirty}
                onClick={() => void save()}
              >
                <Save />
                保存
              </Button>
              <Button
                variant="default"
                disabled={actionsDisabled || dirty}
                onClick={() => selectPublish({ ...record, resourceId: record.id })}
              >
                <ArrowUpRight />
                发布
              </Button>
            </div>
          </header>

          {!publish && <ErrorMessage message={error} />}
          <HomeConfiguration draft={draft} disabled={busy || deleting} change={change} iconUpload={iconUpload}
            questions={questionText} onQuestions={setQuestionText} />
        </div>

        <aside className="mh-preview-panel">
          <header>
            <strong>手机预览</strong>
            <span className="mh-preview-size">390 × 844</span>
            <Tooltip content="放大手机预览">
              <Button
                aria-label="放大手机预览"
                size="icon"
                variant="ghost"
                onClick={() => setFull(true)}
              >
                <Maximize />
              </Button>
            </Tooltip>
          </header>
          <div className="mh-preview-body">
            <MobilePhone document={document} preview interactive />
          </div>
        </aside>
      </div>

      <HomeDialog open={full} title="首页草稿预览" onClose={() => setFull(false)}>
        <div className="mh-full-preview">
          <MobilePhone document={document} preview interactive />
        </div>
      </HomeDialog>

      <HomeDialog
        open={Boolean(publish)}
        title="发布首页固定版本"
        onClose={() => {
          if (!busy) setPublish(null);
        }}
        footer={
          <>
            <Button disabled={busy} onClick={() => setPublish(null)}>
              取消
            </Button>
            <Button
              variant="default"
              disabled={busy}
              onClick={() => void publishVersion()}
            >
              {busy ? '发布中…' : '确认发布'}
            </Button>
          </>
        }
      >
        {publish && (
          <>
            <p>
              确认发布「{publish.document.name}」的版本 {publish.revision}？
            </p>
            <p className="studio-muted">
              新会话将使用此版本，已有会话保持不变。
            </p>
            <ErrorMessage message={error} />
          </>
        )}
      </HomeDialog>

      <HomeDialog open={versionsOpen} title="版本记录" onClose={() => setVersionsOpen(false)}>
        <div className="mh-version-list">
          {versions.isPending ? (
            <p role="status">正在读取版本…</p>
          ) : versions.error ? (
            <StudioQueryError
              error={versions.error}
              retry={() => versions.refetch()}
            />
          ) : (
            versions.data.items.length === 0 ? <p>暂无版本记录</p> :
            versions.data.items.map((version) => (
              <article key={version.versionId}>
                <div>
                  <strong>版本 {version.revision}</strong>
                  <small>
                    {formatDate(version.createdAt)} ·{' '}
                    {version.document.name}
                  </small>
                </div>
                <span
                  className={`studio-status ${
                    version.versionId === record.publishedVersionId
                      ? 'studio-status--succeeded'
                      : ''
                  }`}
                >
                  {version.versionId === record.publishedVersionId
                    ? '当前发布'
                    : version.versionId === record.versionId ? '当前草稿' : '历史草稿'}
                </span>
                <Button
                  disabled={
                    busy ||
                    dirty ||
                    version.versionId === record.publishedVersionId
                  }
                  onClick={() => selectPublish(version)}
                >
                  发布此版本
                </Button>
              </article>
            ))
          )}
        </div>
      </HomeDialog>

      {guard}
    </>
  );
}

export function MobileHomePage({
  mode = 'configure',
  onNavigate,
  onHref,
}: {
  mode?: 'configure' | 'experience';
  onNavigate: (page: StudioPageId) => void;
  onHref: (href: string) => void;
}) {
  const client = useQueryClient();
  const directory = useDirectoryLocation(mode === 'configure' ? 'P18' : 'P17', onHref);
  const { query, navigate, search, status, page, pageSize } = directory;
  const selected = query.get('home') ?? '';
  const viewingTemplates =
    mode === 'configure' && !selected && query.get('tab') === 'templates';

  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [deleteTarget, setDeleteTarget] = useState<MobileHomeRecord | null>(
    null
  );
  const [deleting, setDeleting] = useState(false);

  const creationKey = useRef<{ body: string; key: string } | null>(null);

  const showingCustom = mode === 'configure' && !selected && !viewingTemplates;
  const library = homeList(client);
  const homes = useQuery({ ...library, enabled: !selected && !showingCustom });
  const custom = useQuery({
    ...customHomeList(client, { search, status, page, pageSize }),
    enabled: showingCustom,
  });
  usePageBounds(directory, showingCustom ? custom.data?.total : undefined);

  const allItems = homes.data?.items ?? [];
  const builtinTemplates = allItems.filter(item => item.builtinTemplateKey);
  const experienceItems = allItems.filter(item => item.publishedVersionId);
  const customItems = custom.data?.items ?? [];
  const templateCount = showingCustom ? custom.data?.templateCount : builtinTemplates.length;
  const needsTemplates = !selected && templateCount === 0 && (showingCustom ? custom : homes).isSuccess;

  const initialization = useQuery({
    queryKey: ['initialize-mobile-home', ...library.queryKey.slice(2)],
    enabled: needsTemplates,
    retry: false,
    staleTime: Infinity,
    queryFn: async ({ signal }) => {
      await api('/studio/mobile-homes/initialize', {
        method: 'POST',
        body: '{}',
        signal,
      });
      await client.invalidateQueries({ queryKey: library.queryKey });
      return true;
    },
  });

  const detail = useQuery({
    ...homeDetail(client, selected),
    enabled: !!selected,
    initialData: () => customItems.find(item => item.id === selected)
      ?? allItems.find(item => item.id === selected),
    initialDataUpdatedAt: () => customItems.some(item => item.id === selected)
      ? custom.dataUpdatedAt : homes.dataUpdatedAt,
  });

  const record =
    selected && (mode === 'configure' || detail.data?.publishedVersionId)
      ? detail.data
      : undefined;
  const current = selected ? detail : needsTemplates ? initialization : showingCustom ? custom : homes;

  const choose = (id: string) => navigate({ home: id, tab: null });
  const openTemplates = () => navigate({ tab: 'templates' });

  const create = async (source?: MobileHomeRecord) => {
    if (busy) return;
    const document = source
      ? {
          ...editableHome(source.document),
          name: source.document.name.slice(0, 58) + ' 副本',
          cardVersionIds: [],
        }
      : blankHome(null, '自定义首页');
    const body = JSON.stringify(document);
    if (creationKey.current?.body !== body) {
      creationKey.current = { body, key: clientUuid() };
    }
    setBusy(true);
    setError('');
    try {
      const created = await api<MobileHomeRecord>('/studio/design-documents', {
        method: 'POST',
        headers: { 'Idempotency-Key': creationKey.current.key },
        body,
      });
      creationKey.current = null;
      rememberHome(client, created);
      choose(created.id);
      void client.invalidateQueries({ queryKey: listKey });
    } catch (cause) {
      setError(errorText(cause));
    } finally {
      setBusy(false);
    }
  };

  const confirmDelete = async () => {
    if (!deleteTarget || deleting) return;
    const target = deleteTarget;
    setDeleting(true);
    setError('');
    try {
      await api(`/studio/design-documents/${encodeURIComponent(target.id)}`, {
        method: 'DELETE',
      });
      client.setQueryData<{ items: MobileHomeRecord[] }>(
        library.queryKey,
        (old) =>
          old
            ? { items: old.items.filter((item) => item.id !== target.id) }
            : old
      );
      client.removeQueries({
        queryKey: homeDetail(client, target.id).queryKey,
      });
      setDeleteTarget(null);
      if (selected === target.id) {
        choose('');
      }
      await client.invalidateQueries({ queryKey: library.queryKey });
    } catch (cause) {
      setError(errorText(cause));
    } finally {
      setDeleting(false);
    }
  };

  const editingCustom = Boolean(
    record && mode === 'configure' && !record.builtinTemplateKey
  );
  const hasFilter = Boolean(search) || status !== 'all';

  return (
    <section className="mh-page">
      {!editingCustom && (
        <header className="mh-toolbar">
          {selected ? (
            <>
              <Button variant="ghost" onClick={() => choose('')}>
                <ArrowLeft />
                返回{mode === 'configure' ? '我的首页' : '智能体验'}
              </Button>
              <span className="studio-toolbar-spacer" />
              {mode === 'experience' && (
                <Button onClick={() => onNavigate('P18')}>
                  配置 AI 对话首页
                </Button>
              )}
            </>
          ) : viewingTemplates ? (
            <>
              <Button variant="ghost" onClick={() => choose('')}>
                <ArrowLeft />
                返回我的首页
              </Button>
              <span className="mh-toolbar-divider" aria-hidden="true" />
              <strong className="mh-toolbar-heading">首页模板</strong>
              <span className="mh-count-badge">{builtinTemplates.length}</span>
              <span className="studio-muted mh-toolbar-note">
                使用模板会创建一份可编辑的副本
              </span>
              <span className="studio-toolbar-spacer" />
              <Button
                variant="default"
                disabled={busy}
                onClick={() => void create()}
              >
                <Plus />
                自定义首页
              </Button>
            </>
          ) : mode === 'configure' ? (
            <>
              <label className="studio-search-field">
                <Search />
                <Input
                  aria-label="搜索我的首页"
                  placeholder="搜索我的首页名称…"
                  maxLength={120}
                  value={directory.input}
                  onChange={(event) => directory.setInput(event.target.value)}
                />
              </label>
              <Select
                aria-label="首页发布状态"
                value={status}
                onValueChange={directory.onStatus}
              >
                <option value="all">全部状态</option>
                <option value="published">已发布</option>
                <option value="draft">草稿</option>
              </Select>
              <span className="studio-toolbar-spacer" />
              <Button disabled={busy} onClick={openTemplates}>
                <LayoutTemplate />
                首页模板
                {!!templateCount && <span className="mh-count-badge">{templateCount}</span>}
              </Button>
              <Button
                variant="default"
                disabled={busy}
                onClick={() => void create()}
              >
                <Plus />
                自定义首页
              </Button>
            </>
          ) : (
            <>
              <strong className="mh-toolbar-heading">智能体验</strong>
              <span className="studio-toolbar-spacer" />
              <Button onClick={() => onNavigate('P18')}>
                配置 AI 对话首页
              </Button>
            </>
          )}
        </header>
      )}

      <ErrorMessage message={!deleteTarget ? error : ''} />

      {current.isPending && !selected ? (
        <div className="mh-library">
          <PreviewCardsLoading grid="mh-library-grid"
            compact={showingCustom && !needsTemplates}
            label={showingCustom && !needsTemplates ? '正在读取我的首页…' : '正在读取首页模板…'} />
        </div>
      ) : current.isPending ? (
        <EditorLoading label="正在读取首页模板…" />
      ) : current.error ? (
        <StudioQueryError
          error={current.error}
          retry={() => current.refetch()}
        />
      ) : record ? (
        mode === 'experience' ? (
          <H5Experience />
        ) : record.builtinTemplateKey ? (
          <div className="mh-template-detail">
            <div className="mh-template-detail-copy">
              <span className="studio-status studio-status--succeeded">
                内置模板 · 已发布
              </span>
              <h2>{record.document.name}</h2>
              <p>
                内置固定风格模板，可直接体验，也可复制为自己的自定义首页后进行编辑、发布与管理。
              </p>
              <div className="mh-template-detail-actions">
                <Button
                  variant="default"
                  disabled={busy}
                  onClick={() => void create(record)}
                >
                  <Plus />
                  使用模板并自定义
                </Button>
                <Button
                  onClick={() =>
                    onHref(studioHref('P17', { home: record.id }))
                  }
                >
                  <Smartphone />
                  直接体验
                </Button>
              </div>
            </div>
            <MobilePhone document={record.document} preview />
          </div>
        ) : (
          <HomeEditor
            key={record.id}
            record={record}
            deleting={deleting}
            onBack={() => choose('')}
            onRequestDelete={(target) => {
              setError('');
              setDeleteTarget(target);
            }}
            onSaved={(updated) => rememberHome(client, updated)}
          />
        )
      ) : viewingTemplates ? (
        <div className="mh-library">
          <div className="mh-library-grid">
            {builtinTemplates.map((item) => (
              <article className="mh-card" key={item.id}>
                <div className="mh-library-preview">
                  <div className="mh-card-badges">
                    <span className="mh-style-pill">
                      {mobileStyles[item.document.style]} 风格
                    </span>
                  </div>
                  <MobilePhone document={item.document} preview />
                </div>
                <div className="mh-card-body">
                  <h2 title={item.document.name}>{item.document.name}</h2>
                  <p className="mh-card-desc">
                    {item.document.title || '内置固定对话首页模板'}
                  </p>
                  <footer className="mh-card-actions">
                    <Button
                      variant="default"
                      disabled={busy}
                      onClick={() => void create(item)}
                    >
                      使用模板
                    </Button>
                    {item.publishedVersionId && (
                      <Button
                        onClick={() =>
                          onHref(studioHref('P17', { home: item.id }))
                        }
                      >
                        体验
                      </Button>
                    )}
                  </footer>
                </div>
              </article>
            ))}
          </div>
          {!builtinTemplates.length && (
            <div className="mh-empty-box">
              <LayoutTemplate />
              <h2>暂无内置首页模板</h2>
              <p>你也可以直接点击右上角「自定义首页」从空白创建。</p>
            </div>
          )}
        </div>
      ) : mode === 'configure' ? (
        <div className="mh-library" key={JSON.stringify([page, pageSize, status, search])}>
          {customItems.length ? (
            <div className="mh-library-grid">
              {customItems.map((item) => (
                <article className="mh-card" key={item.id}>
                  <HomeCardPreview
                    document={item.document}
                    label={`打开首页 ${item.document.name}`}
                    onOpen={() => choose(item.id)}
                    disabled={busy}
                  >
                    <span className={`studio-status ${item.publishedVersionId ? 'studio-status--succeeded' : ''}`}>
                      {item.publishedVersionId ? '已发布' : '草稿'}
                    </span>
                  </HomeCardPreview>
                  <div className="mh-card-body">
                    <h2 title={item.document.name}>{item.document.name}</h2>
                    <footer className="mh-card-actions">
                      <Button
                        variant="default"
                        disabled={busy || deleting}
                        onClick={() => choose(item.id)}
                      >
                        <Pencil />
                        编辑首页
                      </Button>
                      {item.publishedVersionId && (
                        <Button
                          disabled={busy || deleting}
                          onClick={() =>
                            onHref(studioHref('P17', { home: item.id }))
                          }
                        >
                          体验
                        </Button>
                      )}
                      <Tooltip content="删除首页">
                        <Button
                          variant="ghost"
                          size="icon"
                          className="mh-card-delete-btn"
                          aria-label={`删除 ${item.document.name}`}
                          disabled={busy || deleting}
                          onClick={() => {
                            setError('');
                            setDeleteTarget(item);
                          }}
                        >
                          <Trash2 />
                        </Button>
                      </Tooltip>
                    </footer>
                  </div>
                </article>
              ))}
            </div>
          ) : (
            <div className="mh-empty-box">
              <div className="mh-empty-icon" aria-hidden="true">
                <Smartphone />
              </div>
              <h2>
                {hasFilter
                  ? '没有符合条件的自定义首页'
                  : '还没有创建自定义 AI 对话首页'}
              </h2>
              <p>
                {hasFilter
                  ? '可以清空搜索词或切换状态筛选后重试。'
                  : '从空白创建一个自定义首页，或打开「首页模板」选择内置风格一键复制后自由修改。'}
              </p>
              <div className="mh-empty-actions">
                {hasFilter ? (
                  <Button onClick={directory.clearFilters}>
                    清除筛选
                  </Button>
                ) : (
                  <>
                    <Button
                      variant="default"
                      disabled={busy}
                      onClick={() => void create()}
                    >
                      <Plus />
                      自定义首页
                    </Button>
                    <Button disabled={busy} onClick={openTemplates}>
                      <LayoutTemplate />
                      查看首页模板
                    </Button>
                  </>
                )}
              </div>
            </div>
          )}
        </div>
      ) : (
        <div className="mh-library">
          <p className="studio-muted">
            选择已发布首页开始体验；发送消息前选择已发布智能体。
          </p>
          <div className="mh-library-grid">
            {experienceItems.map((item) => (
              <article className="mh-card" key={item.id}>
                <div className="mh-library-preview">
                  <MobilePhone document={item.document} preview />
                </div>
                <div className="mh-card-body">
                  <h2>{item.document.name}</h2>
                  <p className="mh-card-desc">
                    {item.builtinTemplateKey
                      ? '内置模板 · 已发布'
                      : '我的首页 · 已发布'}
                  </p>
                  <footer className="mh-card-actions">
                    <Button
                      variant="default"
                      onClick={() => choose(item.id)}
                    >
                      直接使用
                    </Button>
                    <Button
                      onClick={() =>
                        onHref(studioHref('P18', { home: item.id }))
                      }
                    >
                      修改配置
                    </Button>
                  </footer>
                </div>
              </article>
            ))}
          </div>
          {!experienceItems.length && (
            <p>暂无已发布首页，请先配置并发布。</p>
          )}
        </div>
      )}

      {showingCustom && current.isSuccess && (
        <DirectoryPagination
          label="首页"
          total={custom.data?.total ?? 0}
          page={page}
          pageSize={pageSize}
          onPage={directory.onPage}
          onPageSize={directory.onPageSize}
          loading={deleting}
        />
      )}

      {/* 删除自定义首页二次确认弹窗 */}
      <Dialog
        open={Boolean(deleteTarget)}
        onOpenChange={(open) => {
          if (!open && !deleting) setDeleteTarget(null);
        }}
      >
        <DialogContent className="studio-confirm-dialog">
          <DialogTitle>删除「{deleteTarget?.document.name}」？</DialogTitle>
          <DialogDescription>
            删除后该自定义首页将从列表中移除，且无法再用于新建体验。已有历史会话中已固定的页面快照不受影响。
          </DialogDescription>
          <ErrorMessage message={error} />
          <div className="dialog-actions">
            <Button
              disabled={deleting}
              onClick={() => setDeleteTarget(null)}
            >
              取消
            </Button>
            <Button
              variant="default"
              className="mh-danger-confirm"
              loading={deleting}
              loadingLabel="删除中…"
              disabled={deleting}
              onClick={() => void confirmDelete()}
            >
              确认删除
            </Button>
          </div>
        </DialogContent>
      </Dialog>
    </section>
  );
}
