import type {AgentRunStatus} from '@agent-studio/contracts/legacy/agent/executions';
import {sessionFilePath, verifiedSessionFile, type SessionFile, type SessionFileInput, type SessionFileResult, type SessionFileAccess} from '@agent-studio/contracts/legacy/agent/sandbox';
import type {MobilePresentation} from '@agent-studio/contracts/legacy/agent/mobile-home';
import {channelMessage, localErrorMessage} from './feedback';
export type {MobilePresentation};
// Public mobile projections intentionally do not include model/tool inputs or Debug evidence.
export type AgentRunView=SessionFileResult & {id:string;sessionId:string;input:string;status:AgentRunStatus;result:{text:string}|null;createdAt:string;lastSequence:string;safeMessage?:string|null};
export type AgentEvent={eventId:string;runId:string;eventType:string;eventSequence?:string;payload:{output?:string}};
export type MobileSessionSummary={sessionId:string;createdAt:string};
export type MobileRunResponse={accepted?:boolean;sessionId?:string;run:AgentRunView|null;presentation:MobilePresentation};
export type SessionView={presentation:MobilePresentation;runs:AgentRunView[]};
export type EventPage={items:AgentEvent[];nextCursor:string|null;run?:AgentRunView};
export class ChannelError extends Error{constructor(public status:number,public code:string,message:string){super(message);}}
export function message(error: unknown) {
  return error instanceof ChannelError ? channelMessage(error.status, error.code) : localErrorMessage(error);
}
export async function channelFailure(response: Response) {
  const body = await response.json().catch(() => null);
  const code = typeof body?.code === 'string' ? body.code : 'CHANNEL_REQUEST_FAILED';
  return new ChannelError(response.status, code, channelMessage(response.status, code));
}
export function authorizationLost(status:number,code:string){return status===401||['MOBILE_PRESENTATION_CHANGED','EXPERIENCE_ACCESS_MODE_CHANGED','EXPERIENCE_UNPUBLISHED','EXPERIENCE_OWNER_UNAVAILABLE','EXPERIENCE_AUDIENCE_DENIED'].includes(code);}
export function submissionUnknown(error:unknown):boolean{return !(error instanceof ChannelError)||error.status>=500||['DELIVERY_RESULT_UNKNOWN','SESSION_PROVISIONING_RESULT_UNKNOWN'].includes(error.code);}
export type ChannelMode='preview-legacy'|'experience';
export class ChannelClient{
  #token:string|null=null;#expires=0;
  constructor(private transport:typeof fetch=fetch.bind(globalThis),private mode:ChannelMode='preview-legacy'){}
  clear(){this.#token=null;this.#expires=0;}
  get authenticated(){return Boolean(this.#token&&Date.now()<this.#expires);}
  async exchange(ticket:string,nonce:string):Promise<{expiresAt:string;presentation:MobilePresentation}>{
    this.clear();
    const result=await this.#request<{accessToken:string;expiresAt:string;presentation:MobilePresentation}>('/exchange',{method:'POST',body:JSON.stringify({ticket,nonce})},false);
    return this.accept(result);
  }
  private accept(result:{accessToken:string;expiresAt:string;presentation:MobilePresentation}){const expires=Date.parse(result.expiresAt);if(!result.accessToken||!Number.isFinite(expires)||expires<=Date.now())throw new ChannelError(401,'CHANNEL_EXPIRED','会话凭证已过期，请重新连接。');this.#token=result.accessToken;this.#expires=expires;return {expiresAt:result.expiresAt,presentation:result.presentation};}
  async guest(publicId:string){if(this.mode!=='experience'||!/^[0-9a-f-]{36}$/i.test(publicId))throw new ChannelError(400,'EXPERIENCE_ID_INVALID','体验标识无效。');this.clear();const response=await this.transport(`/api/mobile/experiences/${publicId}/guest`,{method:'POST',headers:{'Content-Type':'application/json','X-Studio-Request':'1'},body:'{}',credentials:'omit',signal:AbortSignal.timeout(20000)});if(!response.ok)throw await channelFailure(response);return this.accept(await response.json());}
  async #response(path:string,init:RequestInit={},authenticated=true):Promise<Response>{
    // A consumer token is never attached to arbitrary URLs or management endpoints.
    if(!/^\/(?:exchange|presentation|sessions(?:\/[A-Za-z0-9_-]+(?:\/(?:events|cancel))?)?|runs)(?:\?[^#]*)?$/.test(path)
      && !/^\/agent-session-files(?:(?:\/[0-9a-f-]{36}){3})?$/.test(path))
      throw new ChannelError(400,'CHANNEL_PATH_DENIED','该入口不属于手机对话渠道。');
    const headers=new Headers(init.headers);if(init.body)headers.set('Content-Type','application/json');headers.set('X-Studio-Request','1');
    if(authenticated){if(!this.authenticated){this.clear();throw new ChannelError(401,'CHANNEL_EXPIRED','会话凭证已过期，请重新连接。');}headers.set('Authorization',`Bearer ${this.#token}`);}
    const timeout=AbortSignal.timeout(init.method==='POST'?120000:20000);
    const prefix=this.mode==='experience'?'/api/mobile/experience-channel':'/api/mobile/channel';
    const response=await this.transport(prefix+path,{...init,headers,credentials:'omit',redirect:'error',signal:init.signal?AbortSignal.any([init.signal,timeout]):timeout});
    if(!response.ok){const error=await channelFailure(response);if(authorizationLost(error.status,error.code))this.clear();throw error;}
    return response;
  }
  async #request<T>(path:string,init:RequestInit={},authenticated=true):Promise<T>{
    const response=await this.#response(path,init,authenticated);
    return response.json() as Promise<T>;
  }
  fileAccess(signal?:AbortSignal){
    return this.#request<SessionFileAccess>('/agent-session-files',{signal,cache:'no-store'});
  }
  async download(sessionId:string,runId:string,file:SessionFile,signal?:AbortSignal){
    const response=await this.#response(sessionFilePath(sessionId,runId,file.id),{signal,cache:'no-store'});
    return verifiedSessionFile(response,file);
  }
  presentation(){return this.#request<MobilePresentation>('/presentation');}
  sessions(){return this.#request<{items:MobileSessionSummary[]}>('/sessions');}
  session(id:string,signal?:AbortSignal){return this.#request<SessionView>(`/sessions/${encodeURIComponent(id)}`,{signal});}
  events(sessionId:string,runId:string,after:string,signal?:AbortSignal){return this.#request<EventPage>(`/sessions/${encodeURIComponent(sessionId)}/events?${new URLSearchParams({runId,after})}`,{signal});}
  send(body:SessionFileInput & {input:string;sessionId?:string},key:string){if(!body.input.trim()||body.input.length>32768)throw new ChannelError(400,'INPUT_LENGTH','消息需为1至32768个字符。');return this.#request<MobileRunResponse>('/runs',{method:'POST',headers:{'Idempotency-Key':key},body:JSON.stringify(body)});}
  cancel(sessionId:string,runId:string){return this.#request(`/sessions/${encodeURIComponent(sessionId)}/cancel?${new URLSearchParams({runId})}`,{method:'POST',body:'{}'});}
}
export const activeRun=(run:AgentRunView|undefined)=>Boolean(run&&!['succeeded','failed','cancelled','timed_out','unknown'].includes(run.status));
export function mergeEvents(previous:AgentEvent[],incoming:AgentEvent[],runId:string):AgentEvent[]{
  const unique=new Map<string,AgentEvent>();for(const item of [...previous,...incoming])if(item.runId===runId&&item.eventSequence&&/^\d+$/.test(item.eventSequence))unique.set(item.eventSequence,item);
  return [...unique.values()].sort((a,b)=>BigInt(a.eventSequence!)<BigInt(b.eventSequence!)?-1:BigInt(a.eventSequence!)>BigInt(b.eventSequence!)?1:0);
}
export function replyText(run:AgentRunView,events:AgentEvent[]):string{
  if(run.result?.text!==undefined)return run.result.text;
  let output='';for(const event of events.filter(item=>item.runId===run.id)){if(event.eventType==='agent.output.completed'&&typeof event.payload.output==='string')output=event.payload.output;}
  return output;
}
