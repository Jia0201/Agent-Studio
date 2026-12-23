import { useState } from 'react';
import { useQueryClient } from '@tanstack/react-query';
import { Plus } from 'lucide-react';
import { Dialog, DialogContent, DialogTitle, Select } from '@/shared/ui';
import { api, errorText } from '@/shared/api/client';
import type { AgentDraftDefinition } from '@/features/agents/types';
import { RefreshButton, StudioQueryError } from '@/shared/ui/QueryFeedback';
import { AgentResourceWorkspace } from './ResourceWorkspace';
import { useAgentResources, type RuntimeResource } from './ResourceBinding';
import {SkillsPage} from '@/features/resources/SkillsPage';
import {McpPage} from '@/features/resources/McpPage';

export function RuntimeResources({type,applicationId,definition}:{type:RuntimeResource['type'];applicationId:string|null;definition:AgentDraftDefinition|null}){
  if(type==='skill')return <SkillsPage/>;
  if(type==='mcp')return <McpPage/>;
  return <LegacyRuntimeResources type={type} applicationId={applicationId} definition={definition}/>;
}
function LegacyRuntimeResources({type,applicationId,definition}:{type:RuntimeResource['type'];applicationId:string|null;definition:AgentDraftDefinition|null}){
  const query=useAgentResources(),client=useQueryClient();
  const [search,setSearch]=useState(''),[selectedId,setSelectedId]=useState<string>(),[open,setOpen]=useState(false),[saving,setSaving]=useState(false),[error,setError]=useState('');
  const [name,setName]=useState(''),[content,setContent]=useState(''),[url,setUrl]=useState(''),[tools,setTools]=useState(''),[memberKey,setMemberKey]=useState('');
  const label=type==='memory'?'记忆':'MCP';
  const items=query.data?.filter(item=>item.type===type&&item.name.toLowerCase().includes(search.toLowerCase()))??[];
  const selected=items.find(item=>item.id===selectedId);
  const create=async(event:React.FormEvent)=>{event.preventDefault();if(saving)return;setSaving(true);setError('');try{
    const manifest=type==='mcp'?{url,transport:'streamable-http',readOnly:true,allowedTools:tools.split(',').map(item=>item.trim()).filter(Boolean)}:{applicationId,memberKey:memberKey||definition?.members[0]?.key,text:content};
    const result=await api<{id:string}>('/agent-resources',{method:'POST',body:JSON.stringify({type,name,manifest})});
    await client.invalidateQueries({queryKey:['agent-resources']});setSelectedId(result.id);setOpen(false);setName('');setContent('');setUrl('');setTools('');
  }catch(cause){setError(errorText(cause));}finally{setSaving(false);}};
  return <div className="as-page"><div className="as-toolbar"><strong>{label} 资源</strong><span className="as-muted">{items.length} 项</span><span className="as-toolbar__count"/>{!query.isError && <RefreshButton busy={query.isFetching} onRefresh={()=>query.refetch()} />}<button className="as-button as-button--primary" type="button" disabled={type==='memory'&&(!applicationId||!definition)} onClick={()=>{setOpen(true);setError('');}}><Plus/>新建{label}</button></div>{query.error?<StudioQueryError error={query.error} label="重新读取" retry={()=>query.refetch()} />:<AgentResourceWorkspace kind={type} state={query.isPending?'loading':'ready'} items={items.map(item=>({id:item.id,name:item.name,kind:item.type,version:`版本 ${item.currentRevision}`,status:'unknown',detail:`已保存 · 版本 ${item.currentRevision}`}))} query={search} selectedId={selectedId} onQueryChange={setSearch} onSelect={setSelectedId} inspector={selected?<div className="as-inspector-card"><h3>{selected.name}</h3><dl className="as-execution-facts"><div><dt>资源 ID</dt><dd>{selected.id}</dd></div><div><dt>版本 ID</dt><dd>{selected.versionId}</dd></div><div><dt>修订</dt><dd>{selected.currentRevision}</dd></div></dl><p>已保存不代表已执行。返回成员配置绑定后，实际使用结果见运行记录。</p></div>:undefined}/>}
    <Dialog open={open} onOpenChange={next=>{if(!saving)setOpen(next);}}><DialogContent className="as-resource-create-dialog"><DialogTitle>新建{label}</DialogTitle><form onSubmit={event=>void create(event)}><div className="as-resource-create-fields" inert={saving||undefined}><label className="as-field">名称<input required value={name} maxLength={120} onChange={event=>setName(event.target.value)}/></label>{type==='memory'&&<><label className="as-field">所属成员<Select aria-label="记忆所属成员" value={memberKey||definition?.members[0]?.key||''} onValueChange={setMemberKey}>{definition?.members.map(member=><option key={member.key} value={member.key}>{member.name}</option>)}</Select></label><p className="as-inline-note">记忆仅属于当前应用和指定成员，默认不会被其他成员读取。</p></>}{type==='mcp'?<><label className="as-field">服务地址<input required type="url" value={url} placeholder="https://example.com/mcp" onChange={event=>setUrl(event.target.value)}/></label><label className="as-field">允许的只读工具<input required value={tools} placeholder="用英文逗号分隔工具名称" onChange={event=>setTools(event.target.value)}/></label><p className="as-inline-note">仅支持 Streamable HTTP 与显式只读工具白名单。地址中不得填写密钥。</p></>:<label className="as-field">初始记忆<textarea maxLength={50000} rows={8} value={content} onChange={event=>setContent(event.target.value)}/></label>}{error&&<p className="as-error" role="alert">{error}</p>}</div><footer className="as-pane-footer"><button className="as-button" type="button" disabled={saving} onClick={()=>setOpen(false)}>取消</button><button className="as-button as-button--primary" type="submit" disabled={saving}>{saving?'保存中…':'保存资源'}</button></footer></form></DialogContent></Dialog>
  </div>;
}
