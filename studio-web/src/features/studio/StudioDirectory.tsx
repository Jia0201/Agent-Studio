import { NameText } from '@/shared/ui/NameText';
import { defaultPageSize, DirectoryPagination } from '@/shared/ui/DirectoryPagination';
import { useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import {
  ArrowRight,
  Check,
  Copy,
  Pencil,
  Search,
  Trash2,
} from 'lucide-react';
import {
  Button,
  Dialog,
  DialogContent,
  DialogDescription,
  DialogTitle,
  ErrorMessage,
  RefreshButton,
  StudioQueryError,
  Input,
  Select,
  Tooltip,
} from '@/shared/ui';
import { api, errorText } from '@/shared/api/client';
import { agentHref, type StudioPageId } from '@/router';
import { StudioRunsTable } from './StudioHome';
import { AgentAvatar } from '@/features/agents/components/AgentIconPicker';
import type { GalleryApplication, StudioActivity } from './contracts';

export function StudioGallery({ onHref }: { onHref: (href: string) => void }) {
  const client = useQueryClient();
  const gallery = useQuery({
    queryKey: ['studio-gallery'],
    queryFn: () =>
      api<{ items: GalleryApplication[]; nextCursor: string | null }>(
        '/studio/gallery'
      ),
  });
  const [search, setSearch] = useState('');
  const [kind, setKind] = useState('all');
  const [page, setPage] = useState(1);
  const [pageSize, setPageSize] = useState<number>(defaultPageSize);
  const [copiedId, setCopiedId] = useState('');
  const [deletingTarget, setDeletingTarget] =
    useState<GalleryApplication | null>(null);
  const [deleting, setDeleting] = useState(false);
  const [deleteError, setDeleteError] = useState('');

  const items = (gallery.data?.items ?? []).filter(
    (item) =>
      `${item.name} ${item.goal}`
        .toLowerCase()
        .includes(search.toLowerCase()) &&
      (kind === 'all' ||
        (kind === 'single' ? item.memberCount === 1 : item.memberCount > 1))
  );
  const current = Math.min(page, Math.max(1, Math.ceil(items.length / pageSize)));

  const openExperience = (item: GalleryApplication) =>
    onHref(
      agentHref(
        'conversation',
        {
          application: item.id,
          deployment: item.deploymentId,
          release: item.releaseId,
        },
        'P01'
      )
    );

  const openEdit = (item: GalleryApplication) =>
    onHref(`/agents/overview?application=${encodeURIComponent(item.id)}`);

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
    if (!deletingTarget || deleting) return;
    setDeleting(true);
    setDeleteError('');
    try {
      await api(`/agent-applications/${encodeURIComponent(deletingTarget.id)}`, {
        method: 'DELETE',
      });
      client.removeQueries({
        queryKey: ['agent-application', deletingTarget.id],
      });
      setDeletingTarget(null);
      await Promise.all([
        client.invalidateQueries({ queryKey: ['studio-gallery'] }),
        client.invalidateQueries({ queryKey: ['agent-applications'] }),
        client.invalidateQueries({ queryKey: ['studio-overview'] }),
      ]);
    } catch (cause) {
      setDeleteError(errorText(cause));
    } finally {
      setDeleting(false);
    }
  };

  return (
    <section className="studio-directory studio-agent-gallery">
      <div className="studio-content-toolbar">
        <label className="studio-search-field">
          <Search />
          <Input
            aria-label="搜索已发布应用"
            placeholder="搜索应用名称或用途…"
            value={search}
            onChange={(event) => {
              setSearch(event.target.value);
              setPage(1);
            }}
          />
        </label>
        <Select
          aria-label="应用类型"
          value={kind}
          onValueChange={(value) => {
            setKind(value);
            setPage(1);
          }}
        >
          <option value="all">全部类型</option>
          <option value="single">单 Agent</option>
          <option value="multi">多 Agent</option>
        </Select>
      </div>
      <div className="studio-directory-scroll" key={`${current}-${pageSize}-${kind}-${search}`}>
        {gallery.isPending ? (
          <div
            className="studio-skeleton-grid"
            role="status"
            aria-label="正在加载已发布应用"
          >
            {[0, 1, 2, 3].map((n) => (
              <div key={n} />
            ))}
          </div>
        ) : gallery.isError ? (
          <StudioQueryError
            error={gallery.error}
            retry={() => gallery.refetch()}
          />
        ) : items.length ? (
            <div className="studio-app-grid">
              {items
                .slice((current - 1) * pageSize, current * pageSize)
                .map((item) => (
                  <article className="studio-app-card" key={item.id}>
                    <div className="studio-card-heading">
                      <div className="studio-card-identity">
                        <span className="studio-application-icon">
                          <AgentAvatar icon={item.icon} />
                        </span>
                        <div className="studio-card-title-wrap">
                          <h2 title={item.name}>
                            <NameText name={item.name} />
                          </h2>
                          <div className="studio-card-sub">
                            <span className="studio-status studio-status--succeeded">
                              已发布
                            </span>
                            <span>
                              {item.memberCount === 1 ? '单 Agent' : '多 Agent'}
                              {' · '}
                              {item.memberCount} 个成员
                            </span>
                          </div>
                        </div>
                      </div>
                    </div>
                    <p title={item.goal || undefined}>
                      {item.goal || '暂无应用简介'}
                    </p>
                    <footer>
                      <div
                        className="studio-card-quick-actions"
                        role="group"
                        aria-label={`${item.name} 快捷操作`}
                      >
                        <Tooltip
                          content={
                            copiedId === item.id ? '已复制 ID' : '复制智能体 ID'
                          }
                        >
                          <button
                            type="button"
                            className="studio-card-icon-btn"
                            aria-label={`复制 ${item.name} 的智能体 ID`}
                            onClick={() => void copyId(item.id)}
                          >
                            {copiedId === item.id ? <Check /> : <Copy />}
                          </button>
                        </Tooltip>
                        <Tooltip content="修改智能体">
                          <button
                            type="button"
                            className="studio-card-icon-btn"
                            aria-label={`修改 ${item.name}`}
                            onClick={() => openEdit(item)}
                          >
                            <Pencil />
                          </button>
                        </Tooltip>
                        <Tooltip content="删除智能体">
                          <button
                            type="button"
                            className="studio-card-icon-btn studio-card-icon-btn--danger"
                            aria-label={`删除 ${item.name}`}
                            onClick={() => {
                              setDeleteError('');
                              setDeletingTarget(item);
                            }}
                          >
                            <Trash2 />
                          </button>
                        </Tooltip>
                      </div>
                      <Button
                        variant="ghost"
                        className="studio-card-open-btn"
                        onClick={() => openExperience(item)}
                      >
                        打开应用
                        <ArrowRight />
                      </Button>
                    </footer>
                  </article>
                ))}
            </div>
        ) : (
          <div className="studio-empty-inline">
            <h2>
              {search || kind !== 'all' ? '没有符合条件的应用' : '暂无已发布应用'}
            </h2>
            <p>
              {search || kind !== 'all'
                ? '调整筛选条件后重试。'
                : '在 Agent 操场完成配置并发布后，应用会出现在这里。'}
            </p>
            {(search || kind !== 'all') && (
              <Button onClick={() => { setSearch(''); setKind('all'); setPage(1); }}>清除筛选</Button>
            )}
          </div>
        )}
      </div>

      {gallery.isSuccess && (
        <DirectoryPagination
          label="Agent 广场"
          total={items.length}
          page={current}
          pageSize={pageSize}
          onPage={setPage}
          onPageSize={size => { setPageSize(size); setPage(1); }}
          loading={gallery.isFetching}
        />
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
    </section>
  );
}

export function StudioObservation({ onHref }: { onHref: (href: string) => void }) {
  const overview = useQuery({
    queryKey: ['studio-overview', 'activity'],
    queryFn: () => api<StudioActivity>('/studio/overview?section=activity'),
  });
  const [search, setSearch] = useState('');
  const [status, setStatus] = useState('all');
  const items = (overview.data?.recentRuns ?? []).filter(
    (item) =>
      (status === 'all' || item.status === status) &&
      `${item.applicationName} ${item.input} ${item.id}`
        .toLowerCase()
        .includes(search.toLowerCase())
  );
  return (
    <section className="studio-directory">
      <div className="studio-content-toolbar">
        <div className="studio-tab-group" role="group" aria-label="观测类型">
          <Button aria-pressed variant="ghost">
            Agent 运行
          </Button>
          <Button variant="ghost" onClick={() => onHref('/observability/debug')}>
            Debug
          </Button>
          <Button
            variant="ghost"
            onClick={() => onHref('/observability/history')}
          >
            模型记录
          </Button>
          <Button variant="ghost" onClick={() => onHref('/observability/usage')}>
            模型统计
          </Button>
        </div>
        <Select aria-label="运行状态" value={status} onValueChange={setStatus}>
          <option value="all">全部状态</option>
          <option value="running">运行中</option>
          <option value="succeeded">已完成</option>
          <option value="failed">失败</option>
          <option value="unknown">结果未知</option>
          <option value="cancelled">已停止</option>
          <option value="timed_out">已超时</option>
        </Select>
        <label className="studio-search-field">
          <Search />
          <Input
            aria-label="搜索运行"
            placeholder="搜索任务、Agent 或 Run ID…"
            value={search}
            onChange={(event) => setSearch(event.target.value)}
          />
        </label>
        <span className="studio-toolbar-spacer" />
        <RefreshButton busy={overview.isFetching} onRefresh={() => overview.refetch()} />
      </div>
      <div className="studio-directory-scroll">
        <p className="studio-muted">
          当前账户最近的 {overview.data?.recentRuns.length ?? '—'} 条 Agent
          运行；完整历史可进入对应应用查看。
        </p>
        {overview.isPending ? (
          <div role="status" className="studio-loading">
            正在读取运行记录…
          </div>
        ) : overview.isError ? (
          <StudioQueryError
            error={overview.error}
            retry={() => overview.refetch()}
          />
        ) : items.length ? (
          <StudioRunsTable runs={items} onHref={onHref} />
        ) : (
          <div className="studio-empty-inline">
            {search || status !== 'all'
              ? '没有符合条件的近期运行'
              : '暂无运行记录'}
          </div>
        )}
      </div>
    </section>
  );
}

export function StudioCapabilityBoundary({
  name,
  description,
  onNavigate,
}: {
  name: string;
  description: string;
  onNavigate: (page: StudioPageId) => void;
}) {
  return (
    <section className="studio-directory">
      <div className="studio-content-toolbar">
        <span className="studio-status">尚未接入</span>
        <span className="studio-toolbar-spacer" />
        <Button onClick={() => onNavigate('P04')}>返回 Agent 操场</Button>
      </div>
      <div className="studio-empty-inline">
        <h2>{name}尚未完成</h2>
        <p>{description}</p>
        <p className="studio-muted">
          此入口不包含演示数据，不代表该功能已经交付。
        </p>
      </div>
    </section>
  );
}
