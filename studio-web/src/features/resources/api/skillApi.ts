import type {SkillDeletion,SkillDocument,SkillWorkspaceDetail,SkillWorkspacePage,SkillWorkspaceSummary,SkillDraftSaved,SkillValidation,SkillImportSource,SkillImportPreview,SkillImportApply,SkillPublication} from '@agent-studio/contracts/skill-workspace';
import {api} from '@/shared/api/client';
const base='/skill-workspaces',at=(id:string)=>`${base}/${encodeURIComponent(id)}`;
const write=(body:unknown,key:string):RequestInit=>({method:'POST',headers:{'Idempotency-Key':key},body:JSON.stringify(body)});
export const listSkills=(search:string,page:number,pageSize:number,signal?:AbortSignal)=>api<SkillWorkspacePage>(base+'?'+new URLSearchParams({search,page:String(page),pageSize:String(pageSize)}),{signal});
export const getSkill=(id:string,signal?:AbortSignal)=>api<SkillWorkspaceDetail>(at(id),{signal});
export async function deleteSkill(item: SkillWorkspaceSummary, key: string) {
  const receipt = await api<SkillDeletion>(at(item.id), {
    method: 'DELETE',
    headers: {'If-Match': `"${item.draftRevision}:${item.publishedRevision}"`, 'Idempotency-Key': key},
  });
  if (receipt?.ok !== true) throw new Error('删除结果未确认，请重新核对列表。');
}
export type ScriptPolicy = {id:string;name:string;timeoutSeconds:number;draftExecution?:boolean};
export const scriptPolicies=(signal:AbortSignal)=>api<{
  items:ScriptPolicy[];
  status:'configured'|'not_configured';
  runtimeStatus:'not_verified';
}>('/agent-sandbox/policies',{signal});
export const saveSkill=(id:string,document:SkillDocument,revision:string,key:string,basePublishedRevision?:string)=>api<SkillDraftSaved>(id?at(id):base,{...write({...document,...(id?{expectedRevision:revision,...(revision==='0'&&basePublishedRevision?{basePublishedRevision}:{})}:{})},key),method:id?'PUT':'POST'});
export const validateSkill=(id:string,digest:string,signal?:AbortSignal)=>api<SkillValidation>(at(id)+'/validate',{method:'POST',signal,body:JSON.stringify({contentDigest:digest})});
export const previewImport=(id:string,source:SkillImportSource)=>api<SkillImportPreview>(at(id)+'/import-preview',{method:'POST',body:JSON.stringify(source)});
export const applyImport=(id:string,body:SkillImportApply,key:string)=>api<SkillDraftSaved>(at(id)+'/import-apply',write(body,key));
export const publishSkill=(id:string,revision:string,digest:string,key:string)=>api<SkillPublication>(at(id)+'/publish',write({expectedRevision:revision,contentDigest:digest},key));
export function workspaceResult<T extends SkillDraftSaved | SkillPublication>(
  key: string, action: 'create'|'save'|'publish', id: string, signal?: AbortSignal,
) {
  const query = new URLSearchParams({action});
  if (id) query.set('id', id);
  return api<T>('/skill-workspaces/requests/' + key + '?' + query, {signal});
}

export type SkillHistory={id:string;version:string|number;versionId:string;createdAt:string};
export type HistoricalSkill=SkillDocument&{id:string;version:string;versionId:string;readOnly:true;contentDigest:string};
export const skillHistory=(id:string)=>api<{items:SkillHistory[]}>(at(id)+'/versions');
export const skillVersion=(id:string,revision:string,signal?:AbortSignal)=>api<HistoricalSkill>(at(id)+'/versions/'+encodeURIComponent(revision),{signal});
export const exportSkill=(id:string,revision?:string,signal?:AbortSignal)=>
  api<SkillDocument & {format:'agent-studio-skill/1'}>(
    at(id)+(revision?'/versions/'+encodeURIComponent(revision):'')+'/export',{signal});
