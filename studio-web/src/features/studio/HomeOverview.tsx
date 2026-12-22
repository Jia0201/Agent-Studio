import { useState } from 'react';
import { useQuery, useQueryClient, type UseQueryResult } from '@tanstack/react-query';
import { ArrowRight, BookOpenText, BriefcaseBusiness, Grid2X2, MessageSquareText } from 'lucide-react';
import { Button, ErrorMessage } from '@/shared/ui';
import {homeList} from '@/features/experience/api/mobileHomeQueries';
import { api, errorText } from '@/shared/api/client';
import type { StudioPageId } from '@/router';
import { A2UI_BASIC_CATALOG_ENTRIES } from '@agent-studio/contracts/a2ui';
import type { HomeTotals, StudioActivity } from './contracts';
import { HomeLinkArt } from './HomeLinkArt';
import { TemplateUseDialog, templateCategories, type ApplicationTemplateRecord } from './TemplateUseDialog';

type PublishedRecord = { id: string; publishedVersionId: string | null };
const templateIcons = { general: Grid2X2, customer_service: MessageSquareText, knowledge: BookOpenText, business: BriefcaseBusiness };

export function HomeOverview({ active, overview, onNavigate, onHref }: { active: boolean; overview: UseQueryResult<StudioActivity>; onNavigate: (page: StudioPageId) => void; onHref: (href: string) => void }) {
  // 与管理页面共享查询键。保存、发布及切换空间后沿用既有缓存失效逻辑。
  const client=useQueryClient();
  const homes=useQuery({...homeList(client),enabled:active});
  const totals = useQuery({ queryKey: ['studio-overview','totals'], queryFn: () => api<HomeTotals>('/studio/overview?section=totals'), enabled: active });
  const templates = useQuery({ queryKey: ['studio-templates'], queryFn: () => api<{ items: ApplicationTemplateRecord[] }>('/studio/design-documents?kind=application_template'), enabled: active });
  const [selected, setSelected] = useState<ApplicationTemplateRecord>();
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
          <span>统计加载失败</span><Button variant="ghost" onClick={() => void item.query.refetch()}>重试</Button>
        </div>}
      </article>)}
    </section>
    <section className="studio-home-section" aria-label="精选模板"><header><h2>精选模板</h2><Button variant="ghost" onClick={() => onNavigate('P26')}><ArrowRight />查看全部</Button></header>
      {templates.isPending ? <div className="studio-template-grid studio-template-loading" aria-label="正在加载模板">{[0, 1, 2, 3].map(n => <div key={n} />)}</div> : templates.isError ? <div className="studio-error"><ErrorMessage message={errorText(templates.error)} /><Button onClick={() => void templates.refetch()}>重新加载模板</Button></div> : templates.data.items.length ? <div className="studio-template-grid">{templates.data.items.slice(0, 4).map(item => {
        const Icon = templateIcons[item.document.category];
        return <article className="studio-home-template" key={item.id}><header><span className={`studio-template-icon studio-template-icon--${item.document.category}`}><Icon /></span><h3>{item.document.name}</h3></header><p>{item.document.description || item.document.goal}</p><div className="studio-template-tags"><span>{templateCategories[item.document.category]}</span><span>{item.document.definition.members.length} 个成员</span></div><Button onClick={() => setSelected(item)}>使用模板</Button></article>;
      })}</div> : <div className="studio-empty-inline studio-home-empty"><strong>暂无可用模板</strong><small>在模板中心将自己的应用保存为模板后，会显示在这里。</small><Button onClick={() => onNavigate('P26')}>打开模板中心</Button></div>}
    </section>
    {selected && <TemplateUseDialog key={`${selected.id}:${selected.versionId}`} template={selected} onClose={() => setSelected(undefined)} onHref={onHref} />}
  </>;
}
