import { useQuery, useQueryClient, type UseQueryResult } from '@tanstack/react-query';
import type { ReactNode } from 'react';
import { ArrowRight, ChevronRight, FileText, PlugZap } from 'lucide-react';
import { Button, RefreshButton, StudioQueryError } from '@/shared/ui';
import {homeList} from '@/features/experience/api/mobileHomeQueries';
import { api } from '@/shared/api/client';
import { workbenchScope } from '@/shared/api/workbenchServices';
import { studioHref, type StudioPageId } from '@/router';
import { A2UI_BASIC_CATALOG_ENTRIES } from '@agent-studio/contracts/a2ui';
import type { HomeTotals, StudioActivity } from './contracts';
import { HomeLinkArt } from './HomeLinkArt';
import { skillsQuery, mcpQuery } from '@/features/resources/api/directoryQueries';

type PublishedRecord = { id: string; publishedVersionId: string | null };
const statusLabels = { draft: '草稿', published: '已发布', modified: '有未发布修改' };

export function HomeOverview({ active, overview, index, children, onNavigate, onHref }: {
  active: boolean;
  overview: UseQueryResult<StudioActivity>;
  index?: UseQueryResult<unknown>;
  children?: (unavailable: boolean) => ReactNode;
  onNavigate: (page: StudioPageId) => void;
  onHref: (href: string) => void;
}) {
  // 与管理页面共享查询键。保存、发布及切换空间后沿用既有缓存失效逻辑。
  const client=useQueryClient();
  const homes=useQuery({...homeList(client),enabled:active});
  const totals = useQuery({
    queryKey: ['studio-overview', 'totals', ...workbenchScope(client)],
    queryFn: ({ signal }) => api<HomeTotals>('/studio/overview?section=totals', { signal }),
    enabled: active,
  });
  const skills = useQuery({ ...skillsQuery(client), enabled: active });
  const mcp = useQuery({ ...mcpQuery(client), enabled: active });
  // 两张卡共用 totals。保留查询订阅，重试时只读每个失败的接口一次。
  const queries = [index, overview, homes, totals, skills, mcp];
  const unavailable = queries.every(query => query?.isError || (query?.isPending && query.errorUpdatedAt > 0));
  if (unavailable) return <>
    {children?.(true)}
    <StudioQueryError error={index?.error ?? overview.error} busy={queries.some(query => query?.isFetching)}
      retry={() => Promise.all(queries.map(query => query?.refetch({cancelRefetch:false})))}/>
  </>;
  const directories = [
    { title: 'Skills', page: 'P13', query: skills },
    { title: 'MCP', page: 'P15', query: mcp },
  ] as const;
  const publicationStats = (query: UseQueryResult<{items:PublishedRecord[]}>, label: string) => [
    [label, query.isError ? undefined : query.data?.items.length],
    ['已发布', query.isError ? undefined : query.data?.items.filter(item => item.publishedVersionId).length],
    ['未发布', query.isError ? undefined : query.data?.items.filter(item => !item.publishedVersionId).length],
  ] as const;
  const data = overview.isError ? undefined : overview.data;
  const counts=totals.isError?undefined:totals.data;
  const cards=counts?.cards;
  const quickLinks = [
    { id: 'P18' as const, art: 'chat' as const, title: 'AI 对话首页', detail: '配置手机端首页与布局', stats: publicationStats(homes, '首页配置'), query: homes },
    { id: 'P25' as const, art: 'cards' as const, title: '卡片配置', detail: 'A2UI 业务范例与空间主题', stats: [['卡片范例', cards?.total], ['可用范例', cards?.published], ['基础组件', A2UI_BASIC_CATALOG_ENTRIES.length]] as const, query: totals },
    { id: 'P04' as const, art: 'bot' as const, title: 'Agent 操场', detail: '配置与调试 Agent', stats: [['我的 Agent', counts?.applications.total], ['已发布', counts?.applications.published], ['等待发布', counts?.applications.draft]] as const, query: totals },
    { id: 'P20' as const, art: 'monitor' as const, title: '运行观测', detail: '查看运行与会话记录', stats: [['最近记录', data?.recentRunsError?undefined:data?.recentRuns.length], ['其中失败', data?.recentRunsError?undefined:data?.recentRuns.filter(run => run.status === 'failed').length]] as const, query: overview },
  ];
  return <>
    {children?.(false)}
    <section className="studio-home-links" aria-label="管理入口">
      {quickLinks.map(item => <article className="studio-home-link" data-art={item.art} key={item.id}>
        <button className="studio-home-link-head" type="button" onClick={() => onNavigate(item.id)}>
          <strong>{item.title}<ArrowRight aria-hidden="true" /></strong>
          <small>{item.detail}</small>
          <HomeLinkArt art={item.art}/>
        </button>
        <div className="studio-home-link-stats" aria-label={`${item.title}统计`} aria-busy={item.query.isPending}>
          {item.stats.map(([label, value]) => <div key={label}><b>{value ?? '—'}</b><span>{label}</span></div>)}
        </div>
        {item.query.isError && <div className="studio-home-card-error">
          <span>统计加载失败</span><RefreshButton label="重试" aria-label={"刷新"+item.title+"统计"} busy={item.query.isFetching} onRefresh={() => item.query.refetch({cancelRefetch:false})} />
        </div>}
      </article>)}
    </section>
    <div className="studio-home-directories">
      {directories.map(({ title, page, query }) => (
        <section className="studio-home-section" key={page} aria-label={title}>
          <header>
            <h2>{title}</h2>
            <Button variant="ghost" aria-label={`查看全部 ${title}`} onClick={() => onNavigate(page)}>
              查看全部<ArrowRight aria-hidden="true" />
            </Button>
          </header>
          <div className="studio-home-directory" aria-busy={query.isPending}>
            {query.isPending ? <div className="studio-resource-state" role="status">正在加载{title}…</div>
              : query.isError ? <StudioQueryError error={query.error} retry={() => query.refetch()} />
              : !query.data.items.length ? <div className="studio-resource-state">暂无{title === 'Skills' ? ' Skill' : ' MCP'}</div>
              : query.data.items.slice(0, 3).map(item => {
                const skill = 'publishedRevision' in item;
                const Icon = skill ? FileText : PlugZap;
                const detail = skill
                  ? [item.publishedRevision !== '0' && 'v' + item.publishedRevision, item.description].filter(Boolean).join(' · ')
                  : (item.sourceType === 'http' ? 'HTTP API 封装' : '已有 MCP') + ' · 已启用 ' + item.toolsEnabled + ' 个工具';
                return <button className="studio-resource-row" key={item.id} type="button"
                  onClick={() => onHref(studioHref(page, { resource: item.id }))}>
                  <span className={skill ? 'studio-resource-icon' : 'studio-resource-icon is-mcp'}><Icon aria-hidden="true" /></span>
                  <span className="studio-resource-name"><strong title={item.name}>{item.name}</strong><small>{detail}</small></span>
                  <span className="studio-resource-status" data-status={item.status}>{statusLabels[item.status]}</span>
                  <ChevronRight aria-hidden="true" />
                </button>;
              })}
          </div>
        </section>
      ))}
    </div>
  </>;
}
