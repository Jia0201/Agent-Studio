import { useQuery } from '@tanstack/react-query';
import { api, errorText } from '../../api';
import { AgentDataState, AgentSkeleton } from './AgentState';

export type RuntimeResource={id:string;name:string;type:'skill'|'memory'|'mcp';currentRevision:number;versionId:string};
export function useAgentResources(){return useQuery({queryKey:['agent-resources'],queryFn:async()=>(await api<{items:RuntimeResource[]}>('/agent-resources')).items,retry:false});}
export function ResourceBinding({type,selected,onChange,onManage}:{type:RuntimeResource['type'];selected:string[];onChange:(ids:string[])=>void;onManage:()=>void}){
  const resources=useAgentResources();const items=resources.data?.filter(item=>item.type===type)??[];
  const key=(item:RuntimeResource)=>type==='memory'?item.id:item.versionId;
  const missing=selected.filter(id=>!items.some(item=>key(item)===id));
  return <><div className="as-purpose"><strong>已绑定 {selected.length} 项</strong><button className="as-button" type="button" onClick={onManage}>管理资源</button></div>{resources.isPending?<AgentSkeleton rows={3}/>:resources.error?<AgentDataState state="error" title="资源读取失败" description={errorText(resources.error)} action={{label:'重新读取',onClick:()=>void resources.refetch()}}/>:!items.length?<AgentDataState state="empty" title="暂无可绑定资源" description="创建自己的资源后，再返回成员配置绑定。"/>:<div className="as-resource-bindings">{items.map(item=><label key={item.id}><input type="checkbox" checked={selected.includes(key(item))} disabled={!selected.includes(key(item))&&selected.length>=(type==='memory'?8:32)} onChange={event=>onChange(event.target.checked?[...selected,key(item)]:selected.filter(id=>id!==key(item)))}/><span><strong>{item.name}</strong><small>版本 {item.currentRevision}</small></span></label>)}</div>}{missing.length>0&&<div role="alert" className="as-inline-note">有 {missing.length} 项已保存引用不在当前可用列表中，尚未移除。<button type="button" className="as-button" onClick={()=>onChange(selected.filter(id=>!missing.includes(id)))}>移除不可用引用</button></div>}</>;
}
