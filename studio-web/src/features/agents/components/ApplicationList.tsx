import { NameText } from '@/shared/ui/NameText';
import { useMemo, useState, type ReactNode } from 'react';
import { Check, Copy, Link2, Pencil, Plus, Search, Trash2 } from 'lucide-react';
import { AgentAvatar } from './AgentIconPicker';
import {
  Button,
  Dialog,
  DialogContent,
  DialogDescription,
  DialogTitle,
  ErrorMessage,
  Select,
  Tooltip,
} from '@/shared/ui';
import { errorText, formatDate } from '@/shared/api/client';
import type { AgentApplicationSummary, DataState } from '@/features/agents/types';
import { AgentDataState, AgentSkeleton } from './AgentState';

export function AgentApplicationList({
  state,
  applications,
  query,
  onQueryChange,
  onCreate,
  onOpen,
  onDelete,
  onRetry,
  error,
  actions,
}: {
  state: DataState;
  applications: AgentApplicationSummary[];
  query: string;
  onQueryChange: (value: string) => void;
  onCreate: () => void;
  onOpen: (id: string) => void;
  onDelete?: (id: string) => Promise<void>;
  onRetry?: () => void;
  error?: string;
  actions?: ReactNode;
}) {
  const [source, setSource] = useState('all');
  const [status, setStatus] = useState('all');
  const [sort, setSort] = useState('updated');
  const [copiedId, setCopiedId] = useState('');
  const [deletingTarget, setDeletingTarget] =
    useState<AgentApplicationSummary | null>(null);
  const [deleting, setDeleting] = useState(false);
  const [deleteError, setDeleteError] = useState('');

  const items = useMemo(
    () =>
      applications
        .filter(
          (app) =>
            (source === 'all' ||
              (source === 'platform'
                ? app.source !== 'external'
                : app.source === source)) &&
            (status === 'all' ||
              (app.status === 'draft' ? 'pending_publish' : app.status) ===
                status) &&
            `${app.name} ${app.goal ?? ''}`
              .toLocaleLowerCase()
              .includes(query.toLocaleLowerCase())
        )
        .sort((a, b) =>
          sort === 'name'
            ? a.name.localeCompare(b.name, 'zh')
            : b.updatedAt.localeCompare(a.updatedAt)
        ),
    [applications, query, source, status, sort]
  );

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
              onClick={() => setSource(value)}
            >
              {label}
            </button>
          ))}
        </div>
        <label className="as-search">
          <Search aria-hidden="true" />
          <span className="sr-only">搜索应用</span>
          <input
            value={query}
            onChange={(event) => onQueryChange(event.target.value)}
            placeholder="搜索应用名称或业务目标"
          />
        </label>
        <Select aria-label="应用状态" value={status} onValueChange={setStatus}>
          <option value="all">全部状态</option>
          <option value="pending_publish">等待发布</option>
          <option value="published">已发布</option>
          <option value="archived">已归档</option>
        </Select>
        <Select aria-label="应用排序" value={sort} onValueChange={setSort}>
          <option value="updated">最近更新</option>
          <option value="name">名称顺序</option>
        </Select>
        {actions && <div className="as-app-actions">{actions}</div>}
      </div>
      <div className="as-page__scroll">
        {state === 'loading' && <AgentSkeleton rows={3} />}
        {state === 'error' && (
          <AgentDataState
            state="error"
            title="应用加载失败"
            description={error || '未能读取当前账户可访问的应用。'}
            action={onRetry ? { label: '重新加载', onClick: onRetry } : undefined}
          />
        )}
        {(state === 'empty' || state === 'ready') &&
          (items.length ? (
            <>
              <div className="as-card-grid">
                {items.map((application) => (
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
                              <NameText name={application.name} />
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
                    <footer className="as-app-card__footer">
                      <span className="as-app-card__time">
                        {application.publishedVersion ? (
                          <span className="as-app-card__version">
                            v{application.publishedVersion}
                          </span>
                        ) : null}
                        <time dateTime={application.updatedAt}>
                          {formatDate(application.updatedAt)}
                        </time>
                      </span>
                      <div
                        className="as-app-card__actions"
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
                            className="as-card-action-btn"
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
                            className="as-card-action-btn"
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
                              className="as-card-action-btn as-card-action-btn--danger"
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
              <div className="as-list-count">共 {items.length} 个应用</div>
            </>
          ) : (
            <AgentDataState
              state="empty"
              title={applications.length ? '没有匹配的应用' : '还没有应用'}
              description={
                applications.length
                  ? '尝试其他关键词，或清除当前筛选。'
                  : '创建一个 Agent 应用开始配置。'
              }
              action={
                applications.length
                  ? {
                      label: '清除筛选',
                      onClick: () => {
                        setSource('all');
                        setStatus('all');
                        onQueryChange('');
                      },
                    }
                  : {
                      label: '创建应用',
                      onClick: onCreate,
                      icon: <Plus aria-hidden="true" />,
                    }
              }
            />
          ))}
      </div>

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
