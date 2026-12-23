import type {UseQueryResult} from '@tanstack/react-query';
import type {SkillWorkspacePage, SkillWorkspaceSummary} from '@agent-studio/contracts/skill-workspace';
import {ArrowRight, FileText, Plus, Search, Sparkles, Upload} from 'lucide-react';
import {Button, Input, RefreshButton, StudioQueryError} from '@/shared/ui';
import {DirectoryPagination} from '@/shared/ui/DirectoryPagination';
import {NameText} from '@/shared/ui/NameText';
import {skillErrorText} from './lib/skillExecution';
import type {useResourceLocation} from './lib/useResourceLocation';
import {skillStatus, skillSubtitle} from './lib/skillPresentation';
import './styles/skillDirectory.css';

function SkillCard({item, onOpen}: {item: SkillWorkspaceSummary; onOpen: () => void}) {
  const tone = item.status === 'published' ? 'studio-status--succeeded'
    : item.status === 'modified' ? 'studio-status--unknown' : '';
  return <article className="studio-app-card">
    <div className="studio-card-heading">
      <div className="studio-card-identity">
        <span className="studio-resource-icon"><FileText/></span>
        <div className="studio-card-title-wrap">
          <h2><button type="button" onClick={onOpen}><NameText name={item.name} focusable={false}/></button></h2>
          <div className="studio-card-sub">
            <span className={'studio-status ' + tone}>{skillStatus[item.status]}</span>
            {item.publishedRevision !== '0' && <span>{skillSubtitle(item)}</span>}
          </div>
        </div>
      </div>
    </div>
    <p title={item.description}>{item.description || '暂无摘要'}</p>
    <footer>
      <span>个人资源</span>
      <Button variant="ghost" className="studio-card-open-btn" onClick={onOpen}>查看详情<ArrowRight/></Button>
    </footer>
  </article>;
}

type DirectoryProps = {
  route: ReturnType<typeof useResourceLocation>;
  list: UseQueryResult<SkillWorkspacePage>;
  search: string;
  onSearch: (value: string) => void;
  onBuild: () => void;
  onImport: () => void;
};

export function SkillDirectory({route, list, search, onSearch, onBuild, onImport}: DirectoryProps) {
  const {page, pageSize, change} = route;
  const error = list.error ? skillErrorText(list.error) : undefined;
  const refresh = () => list.refetch();
  return <section className="studio-directory skill-directory" aria-label="Skills管理" aria-busy={list.isFetching}>
    <div className="studio-content-toolbar">
      <label className="studio-search-field">
        <Search/>
        <Input type="search" aria-label="搜索 Skills" placeholder="搜索 Skills…" value={search}
          onChange={event => onSearch(event.target.value)}/>
      </label>
      <div className="skill-directory-actions">
        <Button onClick={onBuild}><Sparkles/>智能创建</Button>
        <RefreshButton iconOnly label="刷新 Skills" busy={list.isFetching} onRefresh={refresh}/>
        <Button disabled={!list.data?.limits} onClick={onImport}><Upload/>导入 Skill</Button>
        <Button variant="default" onClick={() => change({resource: 'new', kind: null, type: null})}><Plus/>新建 Skill</Button>
      </div>
    </div>
    <div className="studio-directory-scroll" key={page + '-' + pageSize}>
      {list.isPending ? <div className="studio-skeleton-grid" role="status" aria-label="正在读取 Skills">
        {[0,1,2,3].map(key => <div key={key}/>)}
      </div> : error ? <StudioQueryError error={error} retry={refresh} busy={list.isFetching}/>
      : list.data?.items.length ? <div className="studio-app-grid">
        {list.data.items.map(item => <SkillCard key={item.id} item={item} onOpen={() => change({resource: item.id})}/>)}
      </div> : <div className="studio-empty-inline" role="status">
        <FileText/><p>{search ? '没有符合条件的 Skills' : '暂无 Skills'}</p>
      </div>}
    </div>
    <DirectoryPagination label="Skills" page={page} pageSize={pageSize} total={list.data?.total ?? 0}
      onPage={n => change({page: String(n)})} onPageSize={n => change({pageSize: String(n), page: null})}
      loading={list.isFetching} error={error}/>
  </section>;
}
