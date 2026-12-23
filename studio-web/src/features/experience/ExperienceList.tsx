import { useState } from 'react';
import {
  ArrowRight,
  Bot,
  LayoutTemplate,
  Plus,
  Search,
  Smartphone,
} from 'lucide-react';
import { Button, Input, RefreshButton, Select, StudioQueryError } from '@/shared/ui';
import { DirectoryPagination } from '@/shared/ui/DirectoryPagination';
import { formatDate } from '@/shared/api/client';
import { HomeThumbnail, homeStyleLabels } from './HomeThumbnail';
import {
  experienceStatus,
  type AgentChoice,
  type ExperienceSummary,
  type HomeChoice,
} from './types';

type StatusFilter = 'all' | ExperienceSummary['status'];

export function ExperienceList({
  items,
  total,
  page,
  pageSize,
  status,
  search,
  homes,
  agents,
  loading,
  refreshing,
  error,
  onSearch,
  onPage,
  onPageSize,
  onStatus,
  onClear,
  onOpen,
  onCreate,
  onRefresh,
  onManageHomes,
  createAllowed,
}: {
  items: ExperienceSummary[];
  total: number;
  page: number;
  pageSize: number;
  status: StatusFilter;
  search: string;
  homes: HomeChoice[];
  agents: AgentChoice[];
  loading: boolean;
  refreshing?: boolean;
  error?: string;
  onSearch: (value: string) => void;
  onPage: (value: number) => void;
  onPageSize: (size: number) => void;
  onStatus: (value: string) => void;
  onClear: () => void;
  onOpen: (id: string) => void;
  onCreate: () => void;
  onRefresh: () => void | Promise<unknown>;
  onManageHomes?: () => void;
  createAllowed: boolean;
}) {
  // Keep the retry control in place while React Query clears the previous error.
  const [retryMessage, setRetryMessage] = useState<string>();
  const failure = error || (loading ? retryMessage : undefined);
  async function retry() {
    setRetryMessage(error);
    try {
      await onRefresh();
    } finally {
      setRetryMessage(undefined);
    }
  }
  const hasFilter = Boolean(search.trim()) || status !== 'all';

  return (
    <section className="ex-list" aria-label="智能体验列表">
      <header className="ex-toolbar">
        <label className="studio-search-field">
          <Search />
          <Input
            aria-label="搜索体验"
            maxLength={120}
            placeholder="搜索体验名称…"
            value={search}
            onChange={(event) => onSearch(event.target.value)}
          />
        </label>
        <Select
          aria-label="体验发布状态"
          value={status}
          onValueChange={onStatus}
        >
          <option value="all">全部状态</option>
          <option value="published">已发布</option>
          <option value="draft">草稿</option>
          <option value="offline">已下线</option>
        </Select>
        <span className="studio-toolbar-spacer" />
        {!failure && <RefreshButton aria-label="刷新体验列表" busy={refreshing || loading} onRefresh={onRefresh} />}
        <Button
          variant="default"
          disabled={!createAllowed}
          onClick={onCreate}
        >
          <Plus />
          新建体验
        </Button>
      </header>

      <div className="ex-list-scroll" key={`${page}-${pageSize}-${status}`}>
        {failure ? (
          <StudioQueryError error={failure} busy={refreshing || loading} retry={retry} />
        ) : loading ? (
          <div
            className="ex-skeleton-grid"
            role="status"
            aria-label="正在读取体验应用"
          >
            {[0, 1, 2, 3].map((index) => (
              <div className="ex-skeleton-card" key={index} />
            ))}
          </div>
        ) : items.length ? (
          <div className="ex-experience-grid">
            {items.map((item) => {
              const home = homes.find((candidate) => candidate.id === item.homeId);
              const agent = agents.find(
                (candidate) => candidate.id === item.applicationId
              );
              const statusText =
                item.status === 'published' && item.publishedVersion
                  ? `${experienceStatus[item.status]} v${item.publishedVersion}`
                  : experienceStatus[item.status];
              const styleLabel = home ? homeStyleLabels[home.document.style] : '';

              return (
                <article className="ex-experience-card" key={item.id}>
                  <button
                    type="button"
                    className="ex-card-preview-trigger"
                    aria-label={`打开体验 ${item.name}`}
                    onClick={() => onOpen(item.id)}
                  >
                    <div className="ex-card-preview-badges">
                      {styleLabel ? (
                        <span className="ex-style-pill">{styleLabel}</span>
                      ) : (
                        <span />
                      )}
                      <span className={`ex-status ex-status--${item.status}`}>
                        {statusText}
                      </span>
                    </div>
                    <HomeThumbnail home={home} />
                  </button>

                  <div className="ex-card-content">
                    <div className="ex-card-head">
                      <h2 className="ex-card-title" title={item.name}>
                        <button
                          type="button"
                          className="ex-card-title-btn"
                          onClick={() => onOpen(item.id)}
                        >
                          {item.name}
                        </button>
                      </h2>
                      {item.hasUnpublishedChanges && (
                        <span className="ex-status ex-status--dirty">
                          待发布
                        </span>
                      )}
                    </div>

                    <div className="ex-card-bindings">
                      <div
                        className="ex-card-binding-row"
                        title={agent?.name ?? '智能体信息未返回'}
                      >
                        <Bot />
                        <span>{agent?.name ?? '智能体信息未返回'}</span>
                      </div>
                      <div
                        className="ex-card-binding-row"
                        title={home?.document.name ?? '首页信息未返回'}
                      >
                        <LayoutTemplate />
                        <span>{home?.document.name ?? '首页信息未返回'}</span>
                      </div>
                    </div>

                    <footer className="ex-card-footer">
                      <time dateTime={item.updatedAt}>
                        {formatDate(item.updatedAt)}
                      </time>
                      <button
                        type="button"
                        className="ex-card-open-btn"
                        onClick={() => onOpen(item.id)}
                      >
                        进入体验
                        <ArrowRight />
                      </button>
                    </footer>
                  </div>
                </article>
              );
            })}
          </div>
        ) : (
          <div className="ex-state">
            <div className="ex-state-icon" aria-hidden="true">
              <Smartphone />
            </div>
            <h2>
              {hasFilter ? '没有符合条件的体验应用' : '还没有智能体验应用'}
            </h2>
            <p>
              {hasFilter
                ? '可以清空搜索词或切换状态筛选后重试。'
                : '将已发布的 AI 对话首页与智能体组合为体验应用，即可实时预览、查看耗时并发布对外访问入口。'}
            </p>
            <div className="ex-state-actions">
              {hasFilter ? (
                <Button onClick={onClear}>
                  清除筛选
                </Button>
              ) : (
                <>
                  <Button
                    variant="default"
                    disabled={!createAllowed}
                    onClick={onCreate}
                  >
                    <Plus />
                    新建体验
                  </Button>
                  {onManageHomes && (
                    <Button onClick={onManageHomes}>
                      <LayoutTemplate />
                      配置 AI 对话首页
                    </Button>
                  )}
                </>
              )}
            </div>
          </div>
        )}
      </div>

      <DirectoryPagination
        label="体验"
        total={total}
        page={page}
        pageSize={pageSize}
        onPage={onPage}
        onPageSize={onPageSize}
        loading={loading}
      />
    </section>
  );
}
