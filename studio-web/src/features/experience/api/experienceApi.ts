import {experienceDraftSchema} from '@agent-studio/contracts/experience-applications';
import {api,ApiError} from '@/shared/api/client';
import type {ExperienceCapabilities,ExperienceDetail,ExperienceDraft,ExperiencePublication,ExperienceSummary,PublishSettings} from '@/features/experience/types';
import {readDirectory, type DirectoryParams} from './directory';

const base='/studio/experiences';
export class ExperienceValidationError extends Error{}
export function validateExperienceDraft(value:unknown){const result=experienceDraftSchema.safeParse(value);if(!result.success)throw new ExperienceValidationError('请填写有效的体验名称，并选择首页和智能体。');return result.data;}
export type ExperiencePageResult={items:ExperienceSummary[];total:number;page:number;pageSize:number;capabilities:ExperienceCapabilities&{create:boolean}};
function revision(value:unknown){if(typeof value!=='string'||!/^[1-9][0-9]{0,18}$/.test(value)||BigInt(value)>9223372036854775807n)throw new Error('体验版本合同不兼容，请刷新后重试');return value;}
function publicUrl(raw:string){const url=new URL(raw);if(!['http:','https:'].includes(url.protocol)||url.username||url.password||[...url.searchParams.keys()].some(key=>/key|token|ticket|secret|auth/i.test(key)))throw new Error('对外接入地址无效');return url.href;}
const attribute=(value:string)=>value.replaceAll('&','&amp;').replaceAll('"','&quot;').replaceAll('<','&lt;').replaceAll('>','&gt;');
export function toExperienceDetail(input:unknown):ExperienceDetail{
 const value=input as ExperienceDetail;revision(value.draft.revision);let publication:ExperiencePublication|null=null;
 if(value.publication){revision(value.publication.version);const url=value.publication.url?publicUrl(value.publication.url):undefined;publication={...value.publication,url,...(url?{iframeCode:`<iframe src="${attribute(url)}" title="智能助手" style="width:100%;height:720px;border:0"></iframe>`}:{})};}
 return {...value,publication};
}
export function listExperiences(params: DirectoryParams, signal: AbortSignal) {
  return readDirectory<ExperiencePageResult>(base, params, signal);
}
export async function getExperience(id:string){return toExperienceDetail(await api<unknown>(`${base}/${encodeURIComponent(id)}`));}
export async function createExperience(input:Omit<ExperienceDraft,'revision'>,key:string){return toExperienceDetail(await api<unknown>(base,{method:'POST',headers:{'Idempotency-Key':key},body:JSON.stringify(input)}));}
export async function saveExperience(id:string,input:ExperienceDraft,key:string){const {revision:expected,...body}=input;return toExperienceDetail(await api<unknown>(`${base}/${encodeURIComponent(id)}/draft`,{method:'PATCH',headers:{'If-Match':revision(expected),'Idempotency-Key':key},body:JSON.stringify(body)}));}
export async function publishExperience(id:string,expectedRevision:string,settings:PublishSettings,key:string){return toExperienceDetail(await api<unknown>(`${base}/${encodeURIComponent(id)}/publish`,{method:'POST',headers:{'Idempotency-Key':key},body:JSON.stringify({expectedRevision:revision(expectedRevision),...settings})}));}
export async function unpublishExperience(id:string,expectedRevision:string,key:string){return toExperienceDetail(await api<unknown>(`${base}/${encodeURIComponent(id)}/unpublish`,{method:'POST',headers:{'Idempotency-Key':key},body:JSON.stringify({expectedRevision:revision(expectedRevision)})}));}
export function previewTicket(id:string,expectedRevision:string,nonce:string,audienceOrigin:string,key:string,signal?:AbortSignal){return api<{ticket:string;expiresAt:string}>(`${base}/${encodeURIComponent(id)}/preview-tickets`,{method:'POST',headers:{'Idempotency-Key':key},body:JSON.stringify({expectedRevision:revision(expectedRevision),nonce,audienceOrigin}),signal});}
export function uncertainRequest(cause:unknown){return !(cause instanceof ExperienceValidationError)&&( !(cause instanceof ApiError)||cause.status>=500||cause.status===408||/UNKNOWN|UNCERTAIN|UNCONFIRMED/.test(cause.code??''));}

export type PreviewSessionResult={sessionId:string;presentation:{homeId:string;versionId:string;applicationId?:string;document:{name:string;applicationId?:string|null}};runs:import('@/features/experience/types').PreviewRun[]};
export function previewSessions(id:string){return api<{items:import('@/features/experience/types').PreviewSession[]}>(`${base}/${encodeURIComponent(id)}/preview/sessions`);}
export async function previewSession(id:string,sessionId:string){
 const value=await api<PreviewSessionResult>(`${base}/${encodeURIComponent(id)}/preview/sessions/${encodeURIComponent(sessionId)}`);
 if(value.sessionId!==sessionId)throw new Error('会话读取范围不匹配');
 return {...value,runs:value.runs.map(item=>({...item,sessionId:typeof item.sessionId==='string'?item.sessionId:sessionId,applicationId:item.applicationId||value.presentation.applicationId||value.presentation.document.applicationId||'',configurationVersion:item.configurationVersion||(item as unknown as {applicationVersionId?:string}).applicationVersionId}))};
}
