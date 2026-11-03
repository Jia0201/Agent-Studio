import type { Deployment } from '../../api';
import type { StudioPageId } from '../../routes';
import { StudioHome } from './StudioHome';
import { StudioCapabilityBoundary, StudioGallery, StudioObservation } from './StudioDirectory';
import { StudioSettings, type AppearancePreferences } from './StudioSettings';
import { TenantWorkspace } from './TenantWorkspace';
import { TemplatesPage } from './TemplatesPage';
import { CardsPage } from './CardsPage';
import {H5Experience} from './H5Experience';
import { MobileHomePage } from './MobileHomePage';

const pendingPages:Partial<Record<StudioPageId,{name:string;description:string}>>={
  P22:{name:'知识服务',description:'检索服务连接、授权及查询测试尚未接入。当前不包含伪造的知识检索结果。'},
};

export function StudioPages({page,active,onNavigate,onHref,deployments,preferences,onPreferences}:{page:StudioPageId;active:boolean;onNavigate:(page:StudioPageId)=>void;onHref:(href:string)=>void;deployments:Deployment[];preferences:AppearancePreferences;onPreferences:(preferences:AppearancePreferences)=>void}) {
  const pending=pendingPages[page];
  return <div className="studio-page-host" hidden={!active}>
    <div className="studio-home-host" hidden={page!=='P00'}><StudioHome active={active&&page==='P00'} onNavigate={onNavigate} onHref={onHref} deployments={deployments}/></div>
    {active&&(page==='P01'||page==='P02')&&<StudioGallery onNavigate={onNavigate} onHref={onHref} detailId={page==='P02'?new URLSearchParams(location.hash.split('?')[1]??'').get('id')??'missing':undefined}/>}
    {active&&page==='P10'&&<section className="studio-unavailable-page"><p role="status">该功能暂未开放</p><button className="as-button" onClick={()=>onNavigate('P04')}>返回 Agent 操场</button></section>}
    {active&&page==='P23'&&<TenantWorkspace/>}
    {active&&page==='P28'&&<StudioSettings preferences={preferences} onPreferences={onPreferences}/>}
    {active&&page==='P26'&&<TemplatesPage onHref={onHref}/>}
    {active&&page==='P17'&&<H5Experience onHref={onHref}/>}
    {active&&page==='P18'&&<MobileHomePage key={page} mode="configure" onNavigate={onNavigate} onHref={onHref}/>}
    {active&&(page==='P25'||page==='P27')&&<CardsPage editId={page==='P27'?new URLSearchParams(location.hash.split('?')[1]??'').get('id')??'missing':undefined} onHref={onHref}/>}
    {active&&pending&&<StudioCapabilityBoundary {...pending} onNavigate={onNavigate}/>}
  </div>;
}
