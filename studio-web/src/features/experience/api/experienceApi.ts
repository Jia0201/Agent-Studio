import {isH5SessionId, type H5PreviewAccess} from '@agent-studio/contracts/h5-control';
import {experienceDraftSchema, type ExperiencePreviewSessionPage} from '@agent-studio/contracts/experience-applications';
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
export async function getExperience(id:string,signal?:AbortSignal){return toExperienceDetail(await api<unknown>(`${base}/${encodeURIComponent(id)}`, {signal}));}
export async function createExperience(input:Omit<ExperienceDraft,'revision'>,key:string){return toExperienceDetail(await api<unknown>(base,{method:'POST',headers:{'Idempotency-Key':key},body:JSON.stringify(input)}));}
export async function saveExperience(id:string,input:ExperienceDraft,key:string){const {revision:expected,...body}=input;return toExperienceDetail(await api<unknown>(`${base}/${encodeURIComponent(id)}/draft`,{method:'PATCH',headers:{'If-Match':revision(expected),'Idempotency-Key':key},body:JSON.stringify(body)}));}
export async function publishExperience(id:string,expectedRevision:string,settings:PublishSettings,key:string){return toExperienceDetail(await api<unknown>(`${base}/${encodeURIComponent(id)}/publish`,{method:'POST',headers:{'Idempotency-Key':key},body:JSON.stringify({expectedRevision:revision(expectedRevision),...settings})}));}
export async function unpublishExperience(id:string,expectedRevision:string,key:string){return toExperienceDetail(await api<unknown>(`${base}/${encodeURIComponent(id)}/unpublish`,{method:'POST',headers:{'Idempotency-Key':key},body:JSON.stringify({expectedRevision:revision(expectedRevision)})}));}
export function previewAccess(id: string, expectedRevision: string, audienceOrigin: string, key: string, signal: AbortSignal) {
  return api<H5PreviewAccess>(`${base}/${encodeURIComponent(id)}/preview-access`, {
    method: 'POST', headers: {'Idempotency-Key': key},
    body: JSON.stringify({expectedRevision: revision(expectedRevision), audienceOrigin}), signal,
  });
}
export function uncertainRequest(cause:unknown){return !(cause instanceof ExperienceValidationError)&&( !(cause instanceof ApiError)||cause.status>=500||cause.status===408||/UNKNOWN|UNCERTAIN|UNCONFIRMED/.test(cause.code??''));}

export type PreviewSessionResult={sessionId:string;presentation:{homeId:string;versionId:string;applicationId?:string;document:{name:string;applicationId?:string|null}};runs:import('@/features/experience/types').PreviewRun[]};
export async function previewSessions(
  id: string, { page, pageSize }: Pick<DirectoryParams, 'page' | 'pageSize'>, signal: AbortSignal
) {
  const query = new URLSearchParams({ page: String(page), pageSize: String(pageSize) });
  const value = await api<ExperiencePreviewSessionPage>(
    `${base}/${encodeURIComponent(id)}/preview/sessions?${query}`, { signal }
  );
  if (value?.page !== page || value.pageSize !== pageSize ||
      !Number.isSafeInteger(value.total) || value.total < 0 || !Array.isArray(value.items) ||
      value.items.length > Math.min(pageSize, Math.max(0, value.total - (page - 1) * pageSize)) ||
      value.items.some(item => !isH5SessionId(item?.sessionId) ||
        typeof item.experienceVersion !== 'string' || !/^(0|[1-9][0-9]{0,18})$/.test(item.experienceVersion) ||
        typeof item.createdAt !== 'string' || !Number.isFinite(Date.parse(item.createdAt)))) {
    throw new Error('对话记录分页信息无效，请重新读取。');
  }
  return value;
}

export async function previewSession(id: string, sessionId: string, signal: AbortSignal) {
  const value = await api<PreviewSessionResult>(
    `${base}/${encodeURIComponent(id)}/preview/sessions/${encodeURIComponent(sessionId)}`, { signal }
  );
  if (value?.sessionId !== sessionId || !value.presentation?.document || !Array.isArray(value.runs) ||
      value.runs.some(item => item?.sessionId !== sessionId || !item.id || typeof item.id !== 'string' ||
        typeof item.status !== 'string' ||
        (item.hasActions !== undefined && typeof item.hasActions !== 'boolean') ||
        (item.traceId !== undefined && (typeof item.traceId !== 'string' || !/^[0-9a-f]{32}$/.test(item.traceId))) ||
        (item.durationMs != null && (!Number.isSafeInteger(item.durationMs) || item.durationMs < 0)))) {
    throw new Error('会话读取范围或执行记录不匹配');
  }
  const application = value.presentation.applicationId || value.presentation.document.applicationId || '';
  return { ...value, runs: value.runs.map(item => ({ ...item, applicationId: item.applicationId || application })) };
}
