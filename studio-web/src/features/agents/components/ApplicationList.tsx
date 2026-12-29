import { NameText } from '@/shared/ui/NameText';
import { useState, type ReactNode } from 'react';
import { Check, Copy, Link2, Pencil, Plus, Search, Trash2 } from 'lucide-react';
import { DirectoryPagination } from '@/shared/ui/DirectoryPagination';
import type { ExternalAgentConnectionRecord as Connection } from '@agent-studio/contracts/external-agent-connections';
import { useApplicationDirectory } from '../hooks/useApplicationDirectory';
import { AgentAvatar } from './AgentIconPicker';
import {
  Button,
  Dialog,
  DialogContent,
  DialogDescription,
  DialogTitle,
  ErrorMessage,
  StudioQueryError,
  Select,
  Tooltip,
} from '@/shared/ui';
import { ApiError, errorText, formatDate, type Actor } from '@/shared/api/client';
import type { AgentApplicationSummary } from '@/features/agents/types';
import { AgentDataState, AgentSkeleton } from './AgentState';

export function AgentApplicationList({
  active,
  actor,
  onNavigate,
  onCreate,
  onOpen,
  onDelete,
  actions,
  onEditConnection,
}: {
  active: boolean;
  actor?: Actor;
  onNavigate: (params: URLSearchParams) => void;
  onCreate: () => void;
  onOpen: (id: string) => void;
  onDelete?: (id: string) => Promise<void>;
  actions?: ReactNode;
  onEditConnection: (connection: Connection) => void;
}) {
  const directory = useApplicationDirectory(active, actor, onNavigate);
  const { page, pageSize, source, status, sort, items, total, error, loading } = directory;
  const filtered = !!directory.search || status !== 'all' || source !== 'all';
  const forbidden = error instanceof ApiError && error.status === 403;
  const [copiedId, setCopiedId] = useState('');
  const [deletingTarget, setDeletingTarget] =
    useState<AgentApplicationSummary | null>(null);
  const [deleting, setDeleting] = useState(false);
  const [deleteError, setDeleteError] = useState('');

  const copyId = async (id: string) => {
    try {
      await navigator.clipboard.writeText(id);
      setCopiedId(id);
      setTimeout(() => {
        setCopiedId((prev) => (prev === id ? '' : prev));
      }, 1600);
    } catch {
      // Clipboard may be unavailable in restricted contexts.
    }
  };

  const confirmDelete = async () => {
    if (!deletingTarget || !onDelete || deleting) return;
    setDeleting(true);
    setDeleteError('');
    try {
      await onDelete(deletingTarget.id);
      setDeletingTarget(null);
    } catch (cause) {
      setDeleteError(errorText(cause));
    } finally {
      setDeleting(false);
    }
  };

  return (
    <div className="as-page">
      <div className="as-toolbar as-app-filters">
        <label className="as-search">
          <Search aria-hidden="true" />
          <span className="sr-only">搜索应用</span>
          <input
            type="search"
            value={directory.input}
            maxLength={120}
            onChange={(event) => directory.setInput(event.target.value)}
            placeholder="搜索应用名称或业务目标"
          />
        </label>
        <Select aria-label="应用状态" value={status} onValueChange={directory.setStatus}>
          <option value="all">全部状态</option>
          <option value="pending_publish">{source === 'external' ? '草稿及等待发布' : '等待发布'}</option>
          <option value="published">已发布</option>
          <option value="archived">已归档</option>
        </Select>
        <div className="as-segment" role="group" aria-label="应用来源">
          {[
            ['all', '全部'],
            ['platform', '平台创建'],
            ['external', '外部接入'],
          ].map(([value, label]) => (
            <button
              key={value}
              type="button"
              className={source === value ? 'is-active' : ''}
              aria-pressed={source === value}
              onClick={() => directory.setSource(value)}
            >
              {label}
            </button>
          ))}
        </div>
        {actions && <div className="as-app-actions">{actions}</div>}
      </div>
      <div className="as-page__scroll" key={JSON.stringify([page, pageSize, source, status, sort, directory.search])}>
        {loading ? <AgentSkeleton rows={3} /> : forbidden ? (
          <AgentDataState state="error" title="无权查看此列表"
            description={error.code === 'WORKSPACE_FORBIDDEN' ? '请切换到有访问权限的工作空间。' : '当前请求未获授权。'} />
        ) : error ? (
          <StudioQueryError error={source === 'external' ? '连接草稿加载失败' : error}
            retry={() => directory.retry()} />
        ) : items.length ? (
          <div className="as-card-grid">
            {items.map((application) => 'connection' in application ? (
              <ConnectionCard key={'draft-' + application.connection.id}
                draft={application.connection} onOpen={onEditConnection} />
            ) : (
              <article className="as-app-card" key={application.id}>
                <button
                  type="button"
                  className="as-app-card__body"
                  onClick={() => onOpen(application.id)}
                >
                  <span className="as-app-card__top">
                    <span className="as-app-card__identity">
                      <span className="as-app-card__icon">
                        {application.source === 'external' ? (
                          <Link2 aria-hidden="true" />
                        ) : (
                          <AgentAvatar icon={application.icon} />
                        )}
                      </span>
                      <span className="as-app-card__title-wrap">
                        <strong title={application.name}>
                          <NameText name={application.name} focusable={false} />
                        </strong>
                        <span className="as-app-card__sub">
                          <span>
                            {application.source === 'external'
                              ? '外部接入'
                              : application.memberCount === 1
                                ? '单 Agent'
                                : '多 Agent'}
                          </span>
                          <span>·</span>
                          <span>
                            {application.memberCount == null
                              ? '成员未提供'
                              : `${application.memberCount} 个成员`}
                          </span>
                        </span>
                      </span>
                    </span>
                    <span
                      className={`as-status as-status--${
                        application.status === 'published'
                          ? 'published'
                          : application.status === 'archived'
                            ? 'archived'
                            : 'draft'
                      }`}
                    >
                      {application.status === 'archived'
                        ? '已归档'
                        : application.status === 'published'
                          ? '已发布'
                          : '草稿'}
                    </span>
                  </span>
                  <span
                    className="as-app-card__goal"
                    title={application.goal || undefined}
                  >
                    {application.goal || '未填写应用目标'}
                  </span>
                </button>
                <footer className="directory-card-footer directory-card-footer--timed">
                  <span className="as-app-card__time">
                    <time dateTime={application.updatedAt}>
                      {formatDate(application.updatedAt)}
                    </time>
                    {application.publishedVersion ? (
                      <span className="as-app-card__version">
                        v{application.publishedVersion}
                      </span>
                    ) : null}
                  </span>
                  <div
                    className="studio-card-quick-actions"
                    role="group"
                    aria-label={`${application.name} 快捷操作`}
                  >
                    <Tooltip
                      content={
                        copiedId === application.id
                          ? '已复制 ID'
                          : '复制智能体 ID'
                      }
                    >
                      <button
                        type="button"
                        className="studio-card-icon-btn"
                        aria-label={`复制 ${application.name} 的智能体 ID`}
                        onClick={() => void copyId(application.id)}
                      >
                        {copiedId === application.id ? (
                          <Check />
                        ) : (
                          <Copy />
                        )}
                      </button>
                    </Tooltip>
                    <Tooltip content="修改智能体">
                      <button
                        type="button"
                        className="studio-card-icon-btn"
                        aria-label={`修改 ${application.name}`}
                        onClick={() => onOpen(application.id)}
                      >
                        <Pencil />
                      </button>
                    </Tooltip>
                    {onDelete && (
                      <Tooltip content="删除智能体">
                        <button
                          type="button"
                          className="studio-card-icon-btn studio-card-icon-btn--danger"
                          aria-label={`删除 ${application.name}`}
                          onClick={() => {
                            setDeleteError('');
                            setDeletingTarget(application);
                          }}
                        >
                          <Trash2 />
                        </button>
                      </Tooltip>
                    )}
                  </div>
                </footer>
              </article>
            ))}
          </div>
        ) : source === 'external' ? (
          <AgentDataState state="empty" title="暂无匹配的外部接入"
            description="可调整筛选条件，或选择「接入外部 Agent」保存连接草稿。"
            action={directory.search || status !== 'all' ? {label:'清除筛选', onClick:directory.clear} : undefined} />
        ) : (
          <AgentDataState
            state="empty"
            title={filtered ? '没有匹配的应用' : '还没有应用'}
            description={filtered ? '尝试其他关键词，或清除当前筛选。' : '创建一个 Agent 应用开始配置。'}
            action={filtered
              ? {label: '清除筛选', onClick: directory.clear}
              : {label: '创建应用', onClick: onCreate, icon: <Plus aria-hidden="true" />}}
          />
        )}
      </div>
      {!error && !loading && (
        <DirectoryPagination label="Agent 操场" total={total} page={page} pageSize={pageSize}
          onPage={directory.onPage} onPageSize={directory.onPageSize} />
      )}

      <Dialog
        open={Boolean(deletingTarget)}
        onOpenChange={(open) => {
          if (!open && !deleting) {
            setDeletingTarget(null);
            setDeleteError('');
          }
        }}
      >
        <DialogContent className="studio-confirm-dialog">
          <DialogTitle>
            删除智能体「{deletingTarget?.name ?? ''}」？
          </DialogTitle>
          <DialogDescription>
            删除后将彻底移除该智能体的配置草稿、历史发布版本及相关调试会话，且无法恢复。
          </DialogDescription>
          {deleteError && <ErrorMessage message={deleteError} />}
          <div className="dialog-actions">
            <Button
              disabled={deleting}
              onClick={() => {
                setDeletingTarget(null);
                setDeleteError('');
              }}
            >
              取消
            </Button>
            <Button
              variant="default"
              className="studio-btn-danger"
              loading={deleting}
              loadingLabel="删除中…"
              onClick={() => void confirmDelete()}
            >
              确认删除
            </Button>
          </div>
        </DialogContent>
      </Dialog>
    </div>
  );
}

function ConnectionCard({draft, onOpen}: {
  draft: Connection;
  onOpen: (draft: Connection) => void;
}) {
  const {name, goal} = draft.configuration;
  return (
    <article className="as-app-card">
      <button className="as-app-card__body" type="button" onClick={() => onOpen(draft)}
        aria-label={'编辑连接草稿 ' + name}>
        <span className="as-app-card__top">
          <span className="as-app-card__identity">
            <span className="as-app-card__icon"><Link2 aria-hidden="true" /></span>
            <span className="as-app-card__title-wrap">
              <strong title={name}><NameText name={name} focusable={false} /></strong>
              <span className="as-app-card__sub">外部连接 · 未验证</span>
            </span>
          </span>
          <span className="as-status as-status--draft">草稿</span>
        </span>
        <span className="as-app-card__goal" title={goal}>{goal}</span>
      </button>
      <footer className="directory-card-footer directory-card-footer--timed">
        <span className="as-app-card__time">
          <time dateTime={draft.updatedAt}>{formatDate(draft.updatedAt)}</time>
          <span>修订 {draft.revision}</span>
        </span>
        <div className="studio-card-quick-actions" role="group" aria-label={name + ' 快捷操作'}>
          <Tooltip content="修改连接">
            <button type="button" className="studio-card-icon-btn" onClick={() => onOpen(draft)}
              aria-label={'修改连接 ' + name}><Pencil /></button>
          </Tooltip>
        </div>
      </footer>
    </article>
  );
}
