import {z} from 'zod';
import type {AgentRunView} from './legacy/agent/executions';
const id=z.string().regex(/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i);
const revision=z.string().regex(/^[1-9][0-9]{0,18}$/);
const inLongRange=(value:string)=>BigInt(value)<=9223372036854775807n;
export const experienceDraftSchema=z.object({name:z.string().min(1).max(80).regex(/\S/),homeId:id,applicationId:id}).strict();
// Exact origins, no wildcard, credentials, path, query or fragment. HTTP is development-loopback only.
export function validExperienceOrigin(value:string):boolean{
 try{if(value.trim()!==value||!/^https?:\/\/[^/?#@]+$/.test(value))return false;const parsed=new URL(value);return !!parsed.hostname&&!parsed.hostname.includes('*')&&parsed.port!=='0'&&(parsed.protocol==='https:'||parsed.protocol==='http:'&&['127.0.0.1','localhost','[::1]'].includes(parsed.hostname));}catch{return false;}
}
export const experiencePublishWireSchema=z.object({expectedRevision:revision,accessMode:z.literal('public'),embedOrigins:z.array(z.string().min(1).max(512).regex(/^https?:\/\/[^/?#@]+$/)).max(32).refine(items=>new Set(items).size===items.length)}).strict();
export const experiencePublishSchema=experiencePublishWireSchema.refine(value=>inLongRange(value.expectedRevision)&&value.embedOrigins.every(validExperienceOrigin),{message:'Only exact HTTPS or development-loopback origins are allowed'});
export const experienceUnpublishWireSchema=z.object({expectedRevision:revision}).strict();
export const experienceUnpublishSchema=experienceUnpublishWireSchema.refine(value=>inLongRange(value.expectedRevision));
export type ExperienceDraft=z.infer<typeof experienceDraftSchema>;
export type ExperienceAccessMode='public';
export type ExperienceSummary={id:string;name:string;status:'draft'|'published'|'offline';updatedAt:string;homeId:string;applicationId:string;publishedVersion:string|null;hasUnpublishedChanges:boolean};
export type ExperiencePublication={version:string;publicId:string;url:string;homeId:string;homeVersionId:string;applicationId:string;applicationVersionId:string;configurationRevision:string;configurationSha256:string;releaseId:string;accessMode:ExperienceAccessMode;embedOrigins:string[];publishedAt:string;presentation:unknown};
export type ExperienceDetail={experience:ExperienceSummary;draft:ExperienceDraft&{revision:string};publication?:ExperiencePublication};
export type ExperiencePage={items:ExperienceSummary[];total:number;page:number;pageSize:number;capabilities:{create:boolean;preview:boolean;publish:boolean;publicVisitor:boolean;floating:false}};
/** Management preview endpoint only. Public consumer session responses deliberately omit Debug fields. */
export type ExperiencePreviewSessionPage = {
  items: {sessionId: string; createdAt: string; experienceVersion: string}[];
  total: number;
  page: number;
  pageSize: number;
};
export type ExperiencePreviewSessionResponse={sessionId:string;presentation:unknown;runs:AgentRunView[]};
