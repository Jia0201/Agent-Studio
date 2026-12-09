import {useState,type ReactNode} from 'react';
import {Copy,Plus,Trash2} from 'lucide-react';
import {Dialog,DialogContent,DialogDescription,DialogTitle,Select,Tooltip} from '../../../workbench-ui';
import type {Deployment} from '../../api';
import {clientUuid} from '../../uuid';
import type {AgentDraftDefinition,AgentDraftMember} from './types';
import {PromptFieldButton} from '../../PromptFieldButton';
import {ResourceBinding} from './ResourceBinding';
import {AgentAvatar,AgentIconPicker} from './AgentIconPicker';
import {NameText} from '../../NameText';
import {MemberParameters} from './MemberParameters';

// Hidden sections do not mount resource or parameter queries until requested.
export function MemberConfigSection({label,children}:{label:ReactNode;children:ReactNode}){
 const [expanded,setExpanded]=useState(false);
 return <details className="as-config-section" onToggle={event=>setExpanded(event.currentTarget.open)}><summary>{label}</summary>{expanded&&<div className="as-config-section__body">{children}</div>}</details>;
}

export function MemberConfiguration({saveInHeader=false,definition,publicationStatus,applicationNameField,selectedKey,deployments,deploymentsError,deploymentsLoading,reloadDeployments,onSelect,onChange,onSave,saving,dirty,onResources}:{
 saveInHeader?:boolean;applicationNameField?:ReactNode;publicationStatus?:string;
 definition:AgentDraftDefinition;selectedKey?:string;deployments:Deployment[];onSelect:(key:string)=>void;
 onChange:(definition:AgentDraftDefinition)=>void;onSave:()=>void;saving:boolean;dirty:boolean;onResources:(view:'skills'|'mcp'|'memory')=>void;
 deploymentsError?:string;deploymentsLoading?:boolean;reloadDeployments?:()=>void;
}){
 const [removing,setRemoving]=useState(false);
 const member=definition.members.find(item=>item.key===selectedKey)??definition.members[0];
 if(!member)return <div className="as-empty-member" role="status">请先选择一个成员。</div>;
 const change=(patch:Partial<AgentDraftMember>)=>onChange({...definition,members:definition.members.map(item=>item.key===member.key?{...item,...patch}:item)});
 const add=(copy=false)=>{
  if(definition.members.length>=32)return;
  const key='member_'+clientUuid();
  const next:AgentDraftMember=copy?{...structuredClone(member),key,name:member.name.slice(0,75)+' 副本',allowTargets:[],memoryResourceIds:[]}:{key,name:'新成员',role:'执行成员',systemPrompt:'',deploymentId:null,skillVersionIds:[],mcpConnectionIds:[]};
  onChange({...definition,kind:'multi',templateKey:definition.templateKey==='single'?'sequential':definition.templateKey,members:[...definition.members,next]});onSelect(key);
 };
 const policy=member.executionPolicy??{maxTurns:20,timeoutSeconds:300};
 const context=member.contextPolicy??{triggerRatio:.75,reserveRatio:.5,toolResultLimit:20000};
 return <div className="as-member-config as-member-config--page">
  <div className="as-member-mobile"><Select aria-label="当前成员" value={member.key} onValueChange={onSelect}>{definition.members.map(item=><option key={item.key} value={item.key}>{item.name}</option>)}</Select><button type="button" className="as-button" onClick={()=>add()} disabled={definition.members.length>=32}>添加成员</button></div>
  <aside className="as-member-list"><div className="as-pane-title"><strong>成员</strong><span>{definition.members.length}</span><Tooltip content="添加成员"><button type="button" className="as-icon-button" aria-label="添加成员" onClick={()=>add()} disabled={definition.members.length>=32}><Plus/></button></Tooltip></div><div className="as-pane-scroll">{definition.members.map((item,index)=><button type="button" key={item.key} className={item.key===member.key?'is-active':''} onClick={()=>onSelect(item.key)}><span className="as-member-avatar"><AgentAvatar icon={item.icon}/></span><span><strong><NameText name={item.name}/></strong><small>{definition.templateKey==='supervisor'&&index===0?'入口 Agent':item.role}</small></span></button>)}</div></aside>
  <section className="as-member-editor"><div className="as-pane-title"><strong><NameText name={member.name}/></strong><span className="as-toolbar__count"/><Tooltip content="复制成员"><button type="button" className="as-icon-button" aria-label="复制成员" onClick={()=>add(true)} disabled={definition.members.length>=32}><Copy/></button></Tooltip><Tooltip content="移除成员"><button type="button" className="as-icon-button" aria-label="移除成员" disabled={definition.members.length<2||definition.templateKey==='supervisor'&&member.key===definition.members[0].key} onClick={()=>setRemoving(true)}><Trash2/></button></Tooltip></div>
   <div className="as-member-editor__content">
    {applicationNameField}
    <div className="as-member-basics">
     <div className="as-field"><label htmlFor="member-name">成员名称</label><input id="member-name" required value={member.name} maxLength={80} onChange={event=>change({name:event.target.value})}/></div>
     <div className="as-field"><label>模型配置</label><Select aria-label="成员模型配置" value={member.deploymentId??''} onValueChange={value=>change({deploymentId:value||null})}><option value="">选择我的模型配置</option>{deployments.filter(item=>item.config.capabilities.operations.includes('chat')).map(item=><option key={item.id} value={item.id}>{item.name} · {item.config.model}</option>)}</Select></div>
     {deploymentsError&&<p role="alert" className="as-error">{deploymentsError} <button type="button" className="as-button" onClick={reloadDeployments}>重新加载</button></p>}{deploymentsLoading&&<p role="status">正在读取模型配置…</p>}
     <div className="as-field"><div className="as-prompt-label"><label htmlFor="member-prompt">系统提示词</label><PromptFieldButton key={member.key} operation="agent" value={member.systemPrompt} onChange={systemPrompt=>change({systemPrompt})} targetId="member-prompt"/></div><textarea id="member-prompt" className="as-prompt-editor" value={member.systemPrompt} maxLength={32000} placeholder="定义当前成员的职责、约束和输出要求" onChange={event=>change({systemPrompt:event.target.value})}/></div>
    </div>
    <MemberConfigSection label="头像与职责"><AgentIconPicker key={member.key} value={member.icon} onChange={icon=>change({icon})}/><div className="as-field"><label htmlFor="member-role">职责</label><input id="member-role" required value={member.role} maxLength={80} onChange={event=>change({role:event.target.value})}/></div></MemberConfigSection>
    <MemberConfigSection label={<>Skills <span className="as-config-count">{member.skillVersionIds.length}</span></>}><ResourceBinding type="skill" selected={member.skillVersionIds} onChange={ids=>change({skillVersionIds:ids})} onManage={()=>onResources('skills')}/></MemberConfigSection>
    <MemberConfigSection label={<>MCP 工具 <span className="as-config-count">{member.mcpConnectionIds.length}</span></>}><ResourceBinding type="mcp" selected={member.mcpConnectionIds} onChange={ids=>change({mcpConnectionIds:ids})} onManage={()=>onResources('mcp')}/></MemberConfigSection>
    {definition.templateKey==='supervisor'&&member.key===definition.members[0].key&&<MemberConfigSection label={<>委派授权 <span className="as-config-count">{member.allowTargets?.length??0}</span></>}>{definition.members.slice(1).map(child=><label className="as-checkbox-row" key={child.key}><input type="checkbox" checked={member.allowTargets?.includes(child.key)??false} onChange={event=>change({allowTargets:event.target.checked?[...member.allowTargets??[],child.key]:member.allowTargets?.filter(key=>key!==child.key)??[]})}/><NameText name={child.name}/></label>)}<p className="as-muted">仅允许委派给选中的成员。</p></MemberConfigSection>}
    <MemberConfigSection label="模型参数"><MemberParameters hideSave={saveInHeader} key={member.key} member={member} change={change} onSave={onSave} saving={saving}/></MemberConfigSection>
    <MemberConfigSection label="上下文与运行限制"><div className="as-policy-grid"><div className="as-field"><label htmlFor="member-turns">最大轮次</label><input id="member-turns" type="number" min={1} max={100} value={policy.maxTurns} onChange={event=>change({executionPolicy:{...policy,maxTurns:Number(event.target.value)}})}/></div><div className="as-field"><label htmlFor="member-timeout">超时（秒）</label><input id="member-timeout" type="number" min={1} max={3600} value={policy.timeoutSeconds} onChange={event=>change({executionPolicy:{...policy,timeoutSeconds:Number(event.target.value)}})}/></div><div className="as-field"><label htmlFor="member-context-trigger">压缩触发比例</label><input id="member-context-trigger" type="number" min={.01} max={.9} step={.01} value={context.triggerRatio} onChange={event=>change({contextPolicy:{...context,triggerRatio:Number(event.target.value)}})}/></div><div className="as-field"><label htmlFor="member-context-reserve">压缩后保留比例</label><input id="member-context-reserve" type="number" min={.01} max={.89} step={.01} value={context.reserveRatio} onChange={event=>change({contextPolicy:{...context,reserveRatio:Number(event.target.value)}})}/></div></div><label className="as-checkbox-row"><input type="checkbox" checked={member.toolIds?.includes('application_context')??false} onChange={event=>change({toolIds:event.target.checked?[...new Set([...(member.toolIds??[]),'application_context' as const])]:(member.toolIds??[]).filter(id=>id!=='application_context')})}/>允许读取当前应用上下文</label></MemberConfigSection>
    <MemberConfigSection label="记忆"><ResourceBinding type="memory" selected={member.memoryResourceIds??[]} onChange={ids=>change({memoryResourceIds:ids})} onManage={()=>onResources('memory')}/><label className="as-checkbox-row"><input type="checkbox" disabled aria-label="记忆写入暂未开放" checked={member.memoryWrite==='append_reply'} onChange={event=>change({memoryWrite:event.target.checked?'append_reply':'off'})}/>允许将回复追加为首个绑定记忆的新修订</label></MemberConfigSection>
   </div>
   {!saveInHeader&&<footer className="as-pane-footer"><span>{dirty?'未保存 · 等待发布':publicationStatus==='published'?'已发布':'已保存 · 等待发布'}</span><button type="button" className="as-button as-button--primary" onClick={onSave} disabled={saving}>{saving?'保存中…':'保存'}</button></footer>}
  </section>
  <Dialog open={removing} onOpenChange={setRemoving}><DialogContent><DialogTitle>移除 <NameText name={member.name}/>？</DialogTitle><DialogDescription>将清理指向该成员的委派授权；历史运行和已发布版本不变。</DialogDescription><button type="button" className="as-button" onClick={()=>setRemoving(false)}>取消</button><button type="button" className="as-button as-button--danger" onClick={()=>{const remaining=definition.members.filter(item=>item.key!==member.key).map(item=>({...item,allowTargets:item.allowTargets?.filter(key=>key!==member.key)}));onChange({...definition,kind:remaining.length===1?'single':definition.kind,templateKey:remaining.length===1?'single':definition.templateKey,members:remaining});onSelect(remaining[0].key);setRemoving(false);}}>确认移除</button></DialogContent></Dialog>
 </div>;
}
