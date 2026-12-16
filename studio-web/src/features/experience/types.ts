import type {MobileHome} from '@agent-studio/contracts/legacy/agent/mobile-home';

export type HomeChoice={id:string;versionId?:string;publishedVersionId:string|null;document:MobileHome;available:boolean};
export type AgentChoice={id:string;name:string;goal:string;applicationVersionId?:string;version?:string;available:boolean};
export type ExperienceDraft={revision:string;name:string;homeId:string;applicationId:string};
export type AccessMode='public'|'customer';
export type PublishSettings={accessMode:AccessMode;embedOrigins:string[]};
export type ExperienceSummary={id:string;name:string;status:'draft'|'published'|'offline';homeId:string;applicationId:string;updatedAt:string;publishedVersion?:string|null;hasUnpublishedChanges?:boolean};
export type ExperiencePublication=PublishSettings&{version:string;homeVersionId:string;applicationVersionId:string;url?:string;iframeCode?:string;floatingCode?:string};
export type ExperienceDetail={experience:ExperienceSummary;draft:ExperienceDraft;publication:ExperiencePublication|null};
export type ExperienceCapabilities={create:boolean;preview:boolean;publish:boolean;publicVisitor:boolean;customerIdentity:boolean;floating:boolean};
export type PreviewSession={sessionId:string;createdAt:string;title?:string;experienceVersion?:string};
export type PreviewRun={id:string;sessionId:string;applicationId:string;input:string;status:string;startedAt?:string|null;completedAt?:string|null;createdAt?:string;durationMs?:number|null;modelDurationMs?:number|null;toolDurationMs?:number|null;configurationVersion?:string};
export const experienceStatus:Record<ExperienceSummary['status'],string>={draft:'草稿',published:'已发布',offline:'已下线'};
export const unavailableCapabilities:ExperienceCapabilities={create:false,preview:false,publish:false,publicVisitor:false,customerIdentity:false,floating:false};
