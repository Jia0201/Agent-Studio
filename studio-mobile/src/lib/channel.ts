import {isH5SessionId, type H5PreviewAccess} from '@agent-studio/contracts/h5-control';
import type {AgentRunStatus} from '@agent-studio/contracts/legacy/agent/executions';
import {sessionFilePath, verifiedSessionFile, type SessionFile, type SessionFileInput, type SessionFileResult, type SessionFileAccess} from '@agent-studio/contracts/legacy/agent/sandbox';
import type {MobilePresentation} from '@agent-studio/contracts/legacy/agent/mobile-home';
import {channelMessage, localErrorMessage, rejectedBeforeSend} from './feedback';
export type {MobilePresentation};
// Public mobile projections intentionally do not include model/tool inputs or Debug evidence.
export const failureLabels = {
  timeout:'本轮等待超时，请先核对已执行的步骤。',
  approval_timeout:'等待审批超时，本次脚本未执行。请重新发起请求并及时确认。',
  stalled:'任务未能继续，请核对现有结果或补充条件。',
  unconfirmed:'执行结果尚未确认，请先查询操作记录，避免重复提交。',
  incomplete:'交付条件尚未满足，请核对任务结果。',
  context:'会话已达到上下文限制，请在新会话中继续。',
  model:'模型暂时未能完成回复，请核对已执行的步骤后再试。',
};
export type AgentRunView = SessionFileResult & {
  failureReason?: keyof typeof failureLabels;
  id: string; sessionId: string; input: string; status: AgentRunStatus; lastSequence: string;
  // A queued receipt precedes both the run-start timestamp and the result.
  createdAt?: string; result?: {text: string} | null;
  scriptApproval?: {approvalId: string; language: string; expiresAt: string; inputSha256: string};
};
export type MobileSessionSummary={sessionId:string;createdAt:string};
export type MobileRunResponse={accepted?:boolean;sessionId?:string;run:AgentRunView|null;presentation:MobilePresentation};
export type SessionView={sessionId:string;presentation:MobilePresentation;runs:AgentRunView[]};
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
export function submissionUnknown(error: unknown): boolean {
  if (!(error instanceof ChannelError)) return true;
  if (rejectedBeforeSend(error.status, error.code)) return false;
  return error.status >= 500 || error.status === 408 ||
    ['DELIVERY_RESULT_UNKNOWN', 'SESSION_PROVISIONING_RESULT_UNKNOWN'].includes(error.code);
}
export type ChannelMode='preview-legacy'|'experience'|'experience-preview';
export class ChannelClient{
  #token:string|null=null;#expires=0;
  #icons = new Map<string, Blob>();
  constructor(private transport:typeof fetch=fetch.bind(globalThis),private mode:ChannelMode='preview-legacy'){}
  clear(){this.#token=null;this.#expires=0;this.#icons = new Map();}
  get preview(){return this.mode==='experience-preview';}
  get streamsReplies(){return this.mode==='experience-preview'||this.mode==='experience';}
  get authenticated(){return Boolean(this.#token&&Date.now()<this.#expires);}
  connectPreview(access: H5PreviewAccess) {
    if (this.mode === 'experience') throw new ChannelError(403,'CHANNEL_MODE_INVALID','请重新打开对话。');
    this.clear();
    return this.accept(access);
  }
  private accept(result:{accessToken:string;expiresAt:string;presentation:MobilePresentation}){const expires=Date.parse(result.expiresAt);if(!result.accessToken||!Number.isFinite(expires)||expires<=Date.now())throw new ChannelError(401,'CHANNEL_EXPIRED','会话凭证已过期，请重新连接。');this.#token=result.accessToken;this.#expires=expires;return {expiresAt:result.expiresAt,presentation:result.presentation};}
  async guest(publicId:string){if(this.mode!=='experience'||!/^[0-9a-f-]{36}$/i.test(publicId))throw new ChannelError(400,'EXPERIENCE_ID_INVALID','体验标识无效。');this.clear();const response=await this.transport(`/api/mobile/experiences/${publicId}/guest`,{method:'POST',headers:{'Content-Type':'application/json','X-Studio-Request':'1'},body:'{}',credentials:'omit',redirect:'error',signal:AbortSignal.timeout(20000)});if(!response.ok)throw await channelFailure(response);return this.accept(await response.json());}
  async #response(path:string,init:RequestInit={}):Promise<Response>{
    // A consumer token is never attached to arbitrary URLs or management endpoints.
    if(!/^\/(?:presentation|icon|sessions(?:\/[A-Za-z0-9_-]+(?:\/(?:events|cancel|approval|icon))?)?|runs)(?:\?[^#]*)?$/.test(path)
      && !/^\/agent-session-files(?:\/(?:exec_[a-f0-9]{32}|[0-9a-f-]{36})(?:\/[0-9a-f-]{36}){2})?$/.test(path))
      throw new ChannelError(400,'CHANNEL_PATH_DENIED','该入口不属于手机对话渠道。');
    const headers=new Headers(init.headers);if(init.body)headers.set('Content-Type','application/json');headers.set('X-Studio-Request','1');
    if(!this.authenticated){this.clear();throw new ChannelError(401,'CHANNEL_EXPIRED','会话凭证已过期，请重新连接。');}
    headers.set('Authorization',`Bearer ${this.#token}`);
    const prefix=this.mode==='preview-legacy'?'/api/mobile/channel':'/api/mobile/experience-channel';
    // A live subscription has a connection deadline and its own read inactivity limit.
    const opening = headers.get('Accept') === 'text/event-stream' ? new AbortController() : undefined;
    const deadline = opening && setTimeout(() => opening.abort(), 20_000);
    const timeout = opening?.signal ?? AbortSignal.timeout(init.method === 'POST' ? 120000 : 20000);
    try {
      const response=await this.transport(prefix+path,{...init,headers,credentials:'omit',redirect:'error',signal:init.signal?AbortSignal.any([init.signal,timeout]):timeout});
      if(!response.ok){const error=await channelFailure(response);if(authorizationLost(error.status,error.code))this.clear();throw error;}
      return response;
    } finally { clearTimeout(deadline); }
  }
  async #request<T>(path:string,init:RequestInit={}):Promise<T>{
    const response=await this.#response(path,init);
    return response.json() as Promise<T>;
  }
  async homeIcon(assetId: string | undefined, sessionId?: string, signal?: AbortSignal) {
    if (typeof assetId !== 'string' || !iconUuid.test(assetId)) return;
    if (sessionId !== undefined && !isH5SessionId(sessionId))
      throw new ChannelError(400, 'CHANNEL_PATH_DENIED', '会话标识无效。');
    // Asset IDs only identify local cache entries. The channel resolves its own authorized home.
    const cache = this.#icons;
    const saved = cache.get(assetId);
    if (saved && this.authenticated) return saved;
    const path = sessionId ? '/sessions/' + sessionId + '/icon' : '/icon';
    const response = await this.#response(path, {signal, cache:'no-store', headers:{Accept:'image/png'}});
    const icon = await readHomeIcon(response);
    if (signal?.aborted || cache !== this.#icons || !this.authenticated) return;
    // Keep at most 2 MiB of icons for this credential, including historical sessions.
    if (cache.size >= 4) cache.delete(cache.keys().next().value!);
    cache.set(assetId, icon);
    return icon;
  }
  fileAccess(signal?:AbortSignal){
    return this.#request<SessionFileAccess>('/agent-session-files',{signal,cache:'no-store'});
  }
  async download(sessionId:string,runId:string,file:SessionFile,signal?:AbortSignal){
    const response=await this.#response(sessionFilePath(sessionId,runId,file.id),{signal,cache:'no-store'});
    return verifiedSessionFile(response,file);
  }
  presentation(){return this.#request<MobilePresentation>('/presentation');}
  sessions(signal?: AbortSignal){return this.#request<{items:MobileSessionSummary[]}>('/sessions',{signal});}
  async session(id:string,signal?:AbortSignal){
    const view = await this.#request<SessionView>(`/sessions/${encodeURIComponent(id)}`,{signal});
    if (view.sessionId !== id || !Array.isArray(view.runs) || view.runs.some(run => run?.sessionId !== id))
      throw new Error('Unexpected session');
    return view;
  }
  async subscribe(sessionId: string, runId: string, after: string, signal: AbortSignal) {
    if (!isH5SessionId(sessionId) || !uuid.test(runId))
      throw new ChannelError(400, 'CHANNEL_PATH_DENIED', '会话或运行标识无效。');
    if (after !== '0' && !durable(after)) throw new ChannelError(400, 'INVALID_CURSOR', '游标无效。');
    const response = await this.#response(`/sessions/${sessionId}/events?${new URLSearchParams({runId, after})}`, {
      signal, cache:'no-store', headers:{Accept:'text/event-stream'},
    });
    if (!response.body || response.headers.get('content-type')?.split(';')[0].trim().toLowerCase() !== 'text/event-stream') {
      void response.body?.cancel().catch(() => {});
      throw new ChannelError(409, 'INVALID_EVENT_STREAM', '未收到会话事件流。');
    }
    return response.body;
  }
  send(body:SessionFileInput & {input:string;sessionId?:string},key:string){if(!body.input.trim()||body.input.length>32768)throw new ChannelError(400,'INPUT_LENGTH','消息需为1至32768个字符。');return this.#request<MobileRunResponse>('/runs',{method:'POST',headers:{'Idempotency-Key':key},body:JSON.stringify(body)});}
  approval(sessionId:string,runId:string,approvalId:string,decision?:'approve'|'reject'){
    return this.#request<{approvalId:string;runId:string;code?:string;inputSha256?:string}>(
      '/sessions/'+encodeURIComponent(sessionId)+'/approval?'+new URLSearchParams({runId}),
      {method:'POST',cache:'no-store',body:JSON.stringify({approvalId,decision})});
  }
  cancel(sessionId:string,runId:string){return this.#request(`/sessions/${encodeURIComponent(sessionId)}/cancel?${new URLSearchParams({runId})}`,{method:'POST',body:'{}'});}
}
export const activeRun=(run:AgentRunView|undefined)=>Boolean(run&&!['succeeded','failed','cancelled','timed_out','unknown'].includes(run.status));
const uuid = /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/;
const iconUuid = /^[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i;
const maxIconBytes = 512 * 1024;
const pngSignature = [137, 80, 78, 71, 13, 10, 26, 10];

async function readHomeIcon(response: Response) {
  const reader = response.body?.getReader();
  const invalid = new ChannelError(502, 'INVALID_HOME_ICON', '首页图标暂时不可用。');
  try {
    if (!reader || response.status !== 200 || response.redirected ||
        response.headers.get('content-type')?.split(';')[0].trim().toLowerCase() !== 'image/png' ||
        Number(response.headers.get('content-length')) > maxIconBytes) throw invalid;
    const chunks: Uint8Array<ArrayBuffer>[] = [];
    let size = 0;
    while (true) {
      const {value, done} = await reader.read();
      if (done) break;
      size += value.byteLength;
      if (size > maxIconBytes) throw invalid;
      chunks.push(value);
    }
    const icon = new Blob(chunks, {type:'image/png'});
    const head = new Uint8Array(await icon.slice(0, pngSignature.length).arrayBuffer());
    if (!pngSignature.every((byte, i) => head[i] === byte)) throw invalid;
    return icon;
  } finally {
    void reader?.cancel().catch(() => {});
  }
}
export const durable = (sequence: unknown): sequence is string =>
  typeof sequence === 'string' && /^[1-9][0-9]{0,17}$/.test(sequence);
