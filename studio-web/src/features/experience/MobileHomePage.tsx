import { AgentAvatar } from '@/features/agents/components/AgentIconPicker';
import { useEffect, useRef, useState, type ReactNode } from 'react';
import { useInRouterContext, useLocation } from 'react-router';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import {
  ArrowLeft,
  ArrowUp,
  ArrowUpRight,
  Check,
  Copy,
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
  Field,
  Input,
  Select,
  Textarea,
  Tooltip,
} from '@/shared/ui';
import { mobileHomeSchema } from '@agent-studio/contracts/legacy/agent/design-documents';
import { type MobileHome } from '@agent-studio/contracts/legacy/agent/mobile-home';
import type { AgentApplicationList } from '@agent-studio/contracts/legacy/agent/applications';
import { MarkdownMessage } from '@/shared/ui/MarkdownMessage';
import { api, errorText, formatDate } from '@/shared/api/client';
import { clientUuid } from '@/shared/lib/uuid';
import {
  studioHref,
  subscribeLocationChange,
  type StudioPageId,
} from '@/router';
import type { AgentMessageView } from '@/features/agents/types';
import { StudioQueryError } from '@/features/studio/StudioDirectory';
import { useNavigationGuard } from '@/features/studio/useNavigationGuard';
import {
  homeDetail,
  homeList,
  loadHomeList,
  rememberHome,
} from './api/mobileHomeQueries';
import { H5Experience } from './H5Experience';
import './styles/mobile-home.css';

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
type HomeStatusFilter = 'all' | 'published' | 'draft';

const listKey = ['studio-design-documents', 'mobile_home'];

export const mobileStyles: Record<MobileHome['style'], string> = {
  chatgpt: 'ChatGPT',
  doubao: '豆包',
  gemini: 'Gemini',
  qwen: '千问',
  deepseek: 'DeepSeek',
};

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
  showAttachments: false,
  showVoice: false,
  cardVersionIds: [],
});

function useMobileHomeSearchParams() {
  const inRouter = useInRouterContext();
  const routerSearch = inRouter ? useLocation().search : null;
  const [fallbackSearch, setFallbackSearch] = useState(() =>
    typeof window === 'undefined' ? '' : window.location.search
  );

  useEffect(() => {
    const sync = () =>
      setFallbackSearch(
        typeof window === 'undefined' ? '' : window.location.search
      );
    return subscribeLocationChange(sync);
  }, []);

  return new URLSearchParams(routerSearch ?? fallbackSearch);
}

function MobileStyleMark({ style }: { style: MobileHome['style'] }) {
  if (style === 'chatgpt')
    return (
      <span
        className="mh-style-badge mh-style-badge--chatgpt"
        aria-hidden="true"
      >
        <svg
          viewBox="0 0 24 24"
          fill="none"
          stroke="currentColor"
          strokeWidth="1.9"
          strokeLinecap="round"
          strokeLinejoin="round"
        >
          <circle cx="12" cy="12" r="8.5" />
          <path d="M8.5 10.5c1-2 3-3 5-2s3 3 2 5-3 3-5 2" />
        </svg>
      </span>
    );
  if (style === 'doubao')
    return (
      <span className="mh-style-badge mh-style-badge--doubao" aria-hidden="true">
        <svg viewBox="0 0 24 24" fill="currentColor">
          <circle cx="9.5" cy="11" r="1.6" />
          <circle cx="14.5" cy="11" r="1.6" />
          <path
            d="M9 15c1.5 1.3 4.5 1.3 6 0"
            fill="none"
            stroke="currentColor"
            strokeWidth="1.8"
            strokeLinecap="round"
          />
        </svg>
      </span>
    );
  if (style === 'gemini')
    return (
      <span className="mh-style-badge mh-style-badge--gemini" aria-hidden="true">
        <svg viewBox="0 0 24 24">
          <defs>
            <linearGradient id="mh-gem-g" x1="0" y1="0" x2="1" y2="1">
              <stop offset="0%" stopColor="#4285f4" />
              <stop offset="52%" stopColor="#9b72cb" />
              <stop offset="100%" stopColor="#d96570" />
            </linearGradient>
          </defs>
          <path
            fill="url(#mh-gem-g)"
            d="M12 2c.7 5.2 4.8 9.3 10 10-5.2.7-9.3 4.8-10 10-.7-5.2-4.8-9.3-10-10 5.2-.7 9.3-4.8 10-10z"
          />
        </svg>
      </span>
    );
  if (style === 'qwen')
    return (
      <span className="mh-style-badge mh-style-badge--qwen" aria-hidden="true">
        <svg
          viewBox="0 0 24 24"
          fill="none"
          stroke="currentColor"
          strokeWidth="2"
          strokeLinecap="round"
          strokeLinejoin="round"
        >
          <path d="M12 3l7.5 4.3v9.4L12 21l-7.5-4.3V7.3L12 3z" />
          <path d="M12 8l3.5 2v4L12 16l-3.5-2v-4L12 8z" />
        </svg>
      </span>
    );
  return (
    <span
      className="mh-style-badge mh-style-badge--deepseek"
      aria-hidden="true"
    >
      <svg
        viewBox="0 0 24 24"
        fill="none"
        stroke="currentColor"
        strokeWidth="1.9"
        strokeLinecap="round"
        strokeLinejoin="round"
      >
        <path d="M4 14c2-4 5.5-6 9.5-6 3 0 5.5 1.5 6.5 4-1.5 2.5-4.5 4-8 4-3.2 0-6-1-8-2z" />
        <circle cx="15" cy="11.5" r="1" fill="currentColor" stroke="none" />
      </svg>
    </span>
  );
}

export function MobilePhone({
  document,
  preview = false,
  messages = [],
  children,
  onQuestion,
  onHistory,
  onNew,
}: {
  document: MobileHome;
  preview?: boolean;
  messages?: AgentMessageView[];
  sessionId?: string;
  children?: ReactNode;
  onQuestion?: (question: string) => void;
  onHistory?: () => void;
  onNew?: () => void;
}) {
  return (
    <div
      className={`mh-phone mh-phone--${document.style}`}
      aria-label={preview ? '首页草稿实时预览' : '已发布手机体验'}
    >
      <div className="mh-phone-status">
        <span>9:41</span>
        <i />
        <span aria-hidden="true">▂▄▆ ▰</span>
      </div>
      <header>
        {document.showHistory ? (
          <Tooltip content="会话记录">
            <Button
              variant="ghost"
              size="icon"
              aria-label="会话记录"
              disabled={preview}
              onClick={onHistory}
            >
              <Menu />
            </Button>
          </Tooltip>
        ) : (
          <span className="mh-phone-icon-space" />
        )}
        <strong className="mh-phone-title">
          {document.name || '未命名首页'}
        </strong>
        <Tooltip content="新建会话">
          <Button
            variant="ghost"
            size="icon"
            aria-label="新建手机会话"
            disabled={preview}
            onClick={onNew}
          >
            <Plus />
          </Button>
        </Tooltip>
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
            <MobileStyleMark style={document.style} />
            <h2>{document.title}</h2>
            {document.description && <p>{document.description}</p>}
            <div className="mh-question-list">
              {document.questions.map((question, index) => (
                <button
                  type="button"
                  key={index}
                  disabled={preview}
                  onClick={() => onQuestion?.(question)}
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
          <span>{document.inputPlaceholder}</span>
          <div>
            <span className="mh-disabled-icon">＋</span>
            <span className="mh-preview-send">
              <ArrowUp />
            </span>
          </div>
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
        <DialogDescription className="sr-only">
          {title}；仅中间内容区域滚动。
        </DialogDescription>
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
  onHref,
  onBack,
  deleting = false,
}: {
  record: MobileHomeRecord;
  onSaved: (record: MobileHomeRecord) => void;
  onRequestDelete: (record: MobileHomeRecord) => void;
  onHref: (href: string) => void;
  onBack: () => void;
  deleting?: boolean;
}) {
  const client = useQueryClient();
  const [draft, setDraft] = useState(record.document);
  const [saved, setSaved] = useState(record.document);
  const [tab, setTab] = useState('页面配置');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [full, setFull] = useState(false);
  const [publish, setPublish] = useState<HomeVersion | null>(null);
  const [copyName, setCopyName] = useState<string | null>(null);
  const [questionText, setQuestionText] = useState(
    record.document.questions.join('\n')
  );

  const saveKey = useRef<{ fingerprint: string; key: string } | null>(null);
  const publishKey = useRef('');
  const copyKey = useRef<{ fingerprint: string; key: string } | null>(null);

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
    queryKey: ['studio-home-versions', record.id],
    queryFn: () =>
      api<{ items: HomeVersion[] }>(`/studio/mobile-homes/${record.id}/versions`),
    enabled: tab === '版本记录',
  });
  const applications = useQuery({
    queryKey: ['mobile-home-applications'],
    queryFn: () => api<AgentApplicationList>('/agent-applications?limit=100'),
  });

  const change = <K extends keyof MobileHome>(key: K, value: MobileHome[K]) =>
    setDraft((current) => (busy ? current : { ...current, [key]: value }));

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
      setSaved(updated.document);
      setDraft(updated.document);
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
    setPublish(version);
    setError('');
  };

  const copy = async () => {
    const name = copyName?.trim();
    if (!name) return;
    const parsed = mobileHomeSchema.safeParse({ ...document, name });
    if (!parsed.success) {
      setError('请先修正首页字段和快捷提问。');
      return;
    }
    const fingerprint = JSON.stringify(parsed.data);
    if (copyKey.current?.fingerprint !== fingerprint) {
      copyKey.current = { fingerprint, key: clientUuid() };
    }
    setBusy(true);
    setError('');
    try {
      await api('/studio/design-documents', {
        method: 'POST',
        headers: { 'Idempotency-Key': copyKey.current.key },
        body: JSON.stringify(parsed.data),
      });
      setCopyName(null);
      copyKey.current = null;
      await refresh();
    } catch (cause) {
      setError(errorText(cause));
    } finally {
      setBusy(false);
    }
  };

  return (
    <>
      <div className="mh-editor-shell">
        <div className="mh-editor-main">
          <div className="mh-editor-actions">
            <Button variant="ghost" onClick={onBack}>
              <ArrowLeft />
              返回
            </Button>
            <strong title={draft.name || '未命名首页'}>
              {draft.name || '未命名首页'}
            </strong>
            <span
              className={`studio-status ${
                dirty ? 'studio-status--unknown' : ''
              }`}
            >
              {dirty ? '未保存修改' : '已保存草稿'} · d{record.revision}
            </span>
            <span className="studio-toolbar-spacer" />
            <Button
              variant="ghost"
              disabled={busy || deleting}
              onClick={() => setCopyName(`${draft.name.slice(0, 58)} 副本`)}
            >
              <Copy />
              另存首页
            </Button>
            <Button
              variant="ghost"
              className="mh-danger-btn"
              disabled={busy || deleting}
              onClick={() => onRequestDelete(record)}
            >
              <Trash2 />
              删除
            </Button>
            <Button
              loading={busy}
              loadingLabel="保存中…"
              disabled={busy || deleting || !dirty}
              onClick={() => void save()}
            >
              <Save />
              {busy ? '保存中…' : '保存草稿'}
            </Button>
            <Button
              disabled={busy || deleting || dirty || !record.publishedVersionId}
              onClick={() =>
                onHref(`/experience?home=${encodeURIComponent(record.id)}`)
              }
            >
              <Smartphone />
              体验已发布
            </Button>
            <Button
              variant="default"
              disabled={busy || deleting || dirty}
              onClick={() => selectPublish({ ...record, resourceId: record.id })}
            >
              <ArrowUpRight />
              发布首页
            </Button>
          </div>

          <div className="mh-tabs" role="tablist" aria-label="首页配置分区">
            {['页面配置', '首页风格', '版本记录'].map((value) => (
              <button
                key={value}
                type="button"
                role="tab"
                aria-selected={tab === value}
                onClick={() => setTab(value)}
              >
                {value}
              </button>
            ))}
          </div>

          <ErrorMessage message={error} />

          {tab === '版本记录' ? (
            <div className="mh-version-list">
              {versions.isPending ? (
                <p role="status">正在读取版本…</p>
              ) : versions.error ? (
                <StudioQueryError
                  error={versions.error}
                  retry={() => void versions.refetch()}
                />
              ) : (
                versions.data?.items.map((version) => (
                  <article key={version.versionId}>
                    <div>
                      <strong>首页修订 d{version.revision}</strong>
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
                        : '历史草稿'}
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
          ) : (
            <fieldset disabled={busy} className="mh-config-scroll mh-config-fieldset">
              {tab === '首页风格' ? (
                <div className="mh-style-grid">
                  {Object.entries(mobileStyles).map(([key, name]) => (
                    <button
                      type="button"
                      key={key}
                      aria-pressed={draft.style === key}
                      onClick={() =>
                        change('style', key as MobileHome['style'])
                      }
                    >
                      <LayoutTemplate />
                      <strong>{name} 风格</strong>
                      <span>
                        {draft.style === key ? (
                          <>
                            <Check />
                            已选用
                          </>
                        ) : (
                          '使用此风格'
                        )}
                      </span>
                    </button>
                  ))}
                </div>
              ) : (
                <>
                  <section className="mh-config-panel">
                    <h2>模板与名称</h2>
                    <Field label="默认智能体（可稍后选择）">
                      <Select
                        aria-label="默认智能体"
                        value={draft.applicationId ?? ''}
                        onValueChange={(value) =>
                          change('applicationId', value || null)
                        }
                      >
                        <option value="">暂不关联，体验时选择</option>
                        {applications.data?.items.map((item) => (
                          <option value={item.id} key={item.id}>
                            {item.name}
                          </option>
                        ))}
                      </Select>
                    </Field>
                    {applications.error && (
                      <StudioQueryError
                        error={applications.error}
                        retry={() => void applications.refetch()}
                      />
                    )}
                    <div className="mh-field-pair">
                      <Field label="首页风格">
                        <Select
                          aria-label="首页风格"
                          value={draft.style}
                          onValueChange={(value) =>
                            change('style', value as MobileHome['style'])
                          }
                        >
                          {Object.entries(mobileStyles).map(([key, name]) => (
                            <option key={key} value={key}>
                              {name} 风格
                            </option>
                          ))}
                        </Select>
                      </Field>
                      <Field label="应用显示名称">
                        <Input
                          aria-label="首页应用显示名称"
                          maxLength={64}
                          value={draft.name}
                          onChange={(event) =>
                            change('name', event.target.value)
                          }
                        />
                      </Field>
                    </div>
                    <Field label="输入框占位文字">
                      <Input
                        value={draft.inputPlaceholder}
                        maxLength={80}
                        onChange={(event) =>
                          change('inputPlaceholder', event.target.value)
                        }
                      />
                    </Field>
                  </section>

                  <section className="mh-config-panel">
                    <h2>首屏内容</h2>
                    <Field label="首屏文字">
                      <Input
                        value={draft.title}
                        maxLength={64}
                        onChange={(event) =>
                          change('title', event.target.value)
                        }
                      />
                    </Field>
                    <Field label="补充文字（选填）">
                      <Input
                        value={draft.description}
                        maxLength={120}
                        onChange={(event) =>
                          change('description', event.target.value)
                        }
                      />
                    </Field>
                    <Field label="快捷提问（每行一条，最多 6 条）">
                      <Textarea
                        value={questionText}
                        onChange={(event) =>
                          setQuestionText(event.target.value)
                        }
                      />
                    </Field>
                  </section>

                  <section className="mh-config-panel">
                    <h2>输入与会话</h2>
                    <label className="mh-toggle">
                      <span>显示会话记录</span>
                      <input
                        type="checkbox"
                        role="switch"
                        checked={draft.showHistory}
                        onChange={(event) =>
                          change('showHistory', event.target.checked)
                        }
                      />
                    </label>
                    <div className="mh-toggle">
                      <span>会话附件 <small>根据当前会话的文件权限自动显示</small></span>
                    </div>
                    <label className="mh-toggle">
                      <span>
                        显示语音入口 <small>尚未接入</small>
                      </span>
                      <input
                        type="checkbox"
                        role="switch"
                        disabled
                        checked={false}
                      />
                    </label>
                  </section>
                </>
              )}
            </fieldset>
          )}
        </div>

        <aside className="mh-preview-panel">
          <header>
            <strong>手机预览</strong>
            <span className="mh-preview-size">390 × 844</span>
            <span className="studio-status">当前草稿</span>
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
            <MobilePhone document={document} preview />
          </div>
        </aside>
      </div>

      <HomeDialog open={full} title="首页草稿预览" onClose={() => setFull(false)}>
        <div className="mh-full-preview">
          <MobilePhone document={document} preview />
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
              发布「{publish.document.name}」修订 d{publish.revision}
              ，仅供后续新会话使用。
            </p>
            <p className="studio-muted">
              已有会话固定的首页和智能体版本不会更改。此操作不发起模型调用。
            </p>
            <ErrorMessage message={error} />
          </>
        )}
      </HomeDialog>

      <HomeDialog
        open={copyName !== null}
        title="另存为首页副本"
        onClose={() => {
          if (!busy) setCopyName(null);
        }}
        footer={
          <>
            <Button disabled={busy} onClick={() => setCopyName(null)}>
              取消
            </Button>
            <Button
              variant="default"
              disabled={busy || !copyName?.trim()}
              onClick={() => void copy()}
            >
              保存副本
            </Button>
          </>
        }
      >
        {copyName !== null && (
          <Field label="首页名称">
            <Input
              maxLength={64}
              value={copyName}
              onChange={(event) => setCopyName(event.target.value)}
            />
          </Field>
        )}
        <ErrorMessage message={error} />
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
  const query = useMobileHomeSearchParams();
  const selected = query.get('home') ?? '';
  const viewingTemplates =
    mode === 'configure' && !selected && query.get('tab') === 'templates';

  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [search, setSearch] = useState('');
  const [statusFilter, setStatusFilter] = useState<HomeStatusFilter>('all');
  const [deleteTarget, setDeleteTarget] = useState<MobileHomeRecord | null>(
    null
  );
  const [deleting, setDeleting] = useState(false);

  const creationKey = useRef<{ body: string; key: string } | null>(null);

  const library = homeList(client);
  const homes = useQuery({ ...library, enabled: !selected });
  const needsTemplates =
    !selected &&
    homes.isSuccess &&
    !homes.data.items.some((item) => item.builtinTemplateKey);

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
      const result = await loadHomeList(signal);
      client.setQueryData(library.queryKey, result);
      return true;
    },
  });

  const detail = useQuery({
    ...homeDetail(client, selected),
    enabled: !!selected,
    initialData: () => homes.data?.items.find((item) => item.id === selected),
    initialDataUpdatedAt: () =>
      client.getQueryState(library.queryKey)?.dataUpdatedAt,
  });

  const allItems = homes.data?.items ?? [];
  const builtinTemplates = allItems.filter((item) =>
    Boolean(item.builtinTemplateKey)
  );
  const customHomes = allItems.filter((item) => !item.builtinTemplateKey);
  const experienceItems = allItems.filter((item) => item.publishedVersionId);

  const filteredCustomHomes = customHomes.filter((item) => {
    const matchesStatus =
      statusFilter === 'all' ||
      (statusFilter === 'published'
        ? Boolean(item.publishedVersionId)
        : !item.publishedVersionId);
    const matchesSearch =
      !search.trim() ||
      `${item.document.name} ${item.document.title} ${mobileStyles[item.document.style]}`
        .toLowerCase()
        .includes(search.trim().toLowerCase());
    return matchesStatus && matchesSearch;
  });

  const record =
    selected && (mode === 'configure' || detail.data?.publishedVersionId)
      ? detail.data
      : undefined;
  const current = selected ? detail : needsTemplates ? initialization : homes;

  const choose = (id: string) =>
    onHref(studioHref(mode === 'configure' ? 'P18' : 'P17', id ? { home: id } : {}));

  const openTemplates = () => onHref(studioHref('P18', { tab: 'templates' }));

  const create = async (source?: MobileHomeRecord) => {
    if (busy) return;
    const document = source
      ? {
          ...source.document,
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
      await Promise.all([
        client.invalidateQueries({ queryKey: listKey }),
        client.invalidateQueries({ queryKey: library.queryKey }),
      ]);
    } catch (cause) {
      setError(errorText(cause));
    } finally {
      setDeleting(false);
    }
  };

  const editingCustom = Boolean(
    record && mode === 'configure' && !record.builtinTemplateKey
  );
  const hasFilter = Boolean(search.trim()) || statusFilter !== 'all';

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
                内置风格模板，使用后将复制为你的自定义首页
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
                  value={search}
                  onChange={(event) => setSearch(event.target.value)}
                />
              </label>
              <Select
                aria-label="首页发布状态"
                value={statusFilter}
                onValueChange={(value) =>
                  setStatusFilter(value as HomeStatusFilter)
                }
              >
                <option value="all">全部状态</option>
                <option value="published">已发布</option>
                <option value="draft">草稿</option>
              </Select>
              <span className="studio-toolbar-spacer" />
              <Button disabled={busy} onClick={openTemplates}>
                <LayoutTemplate />
                首页模板
                {builtinTemplates.length > 0 && (
                  <span className="mh-count-badge">
                    {builtinTemplates.length}
                  </span>
                )}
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

      {current.isPending ? (
        <div className="mh-state-box" role="status">
          正在读取首页模板…
        </div>
      ) : current.error ? (
        <StudioQueryError
          error={current.error}
          retry={() => void current.refetch()}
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
            onHref={onHref}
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
                    <span className="studio-status studio-status--succeeded">
                      内置模板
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
        <div className="mh-library">
          {filteredCustomHomes.length ? (
            <div className="mh-library-grid">
              {filteredCustomHomes.map((item) => (
                <article className="mh-card" key={item.id}>
                  <div
                    className="mh-library-preview mh-library-preview--clickable"
                    onClick={() => choose(item.id)}
                  >
                    <div className="mh-card-badges">
                      <span className="mh-style-pill">
                        {mobileStyles[item.document.style]} 风格
                      </span>
                      <span
                        className={`studio-status ${
                          item.publishedVersionId
                            ? 'studio-status--succeeded'
                            : ''
                        }`}
                      >
                        {item.publishedVersionId ? '已发布' : '草稿'}
                      </span>
                    </div>
                    <MobilePhone document={item.document} preview />
                  </div>
                  <div className="mh-card-body">
                    <h2 title={item.document.name}>{item.document.name}</h2>
                    <p className="mh-card-desc">
                      {item.document.title || '未设置首屏欢迎语'} · d
                      {item.revision}
                    </p>
                    <footer className="mh-card-actions">
                      <Button
                        variant="default"
                        disabled={busy}
                        onClick={() => choose(item.id)}
                      >
                        <Pencil />
                        编辑首页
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
                  <Button
                    onClick={() => {
                      setSearch('');
                      setStatusFilter('all');
                    }}
                  >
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
