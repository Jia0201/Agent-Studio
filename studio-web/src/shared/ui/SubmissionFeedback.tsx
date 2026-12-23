import {ApiError} from '@/shared/api/client';

export type SubmissionPhase='preparing'|'sending'|'accepted'|'failed'|'unknown';
export type LocalSubmission={id:string;text:string;phase:SubmissionPhase;error?:string};
export const submissionLabels:Record<SubmissionPhase,string>={preparing:'正在准备请求…',sending:'正在发送…',accepted:'请求已接收，正在读取运行记录…',failed:'发送失败',unknown:'提交结果未知，请先核对运行记录'};
export function submissionMayHaveBeenAccepted(cause:unknown){
  return !(cause instanceof ApiError)||cause.status>=500||cause.status===408||/UNKNOWN|UNCERTAIN/.test(cause.code??'');
}
export function SubmissionFeedback({phase,error,unknownLabel}:{phase:SubmissionPhase;error?:string;unknownLabel?:string}){
  const label = phase === 'unknown' && unknownLabel ? unknownLabel : submissionLabels[phase];
  return <div className="submission-notice" data-state={phase} role="status" aria-live="polite">{label}{error&&<span> · {error}</span>}</div>;
}
/** A response must never clear text typed after the submitted snapshot. */
export function clearSubmittedDraft(current:string,submitted:string){return current===submitted?'':current;}
