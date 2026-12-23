import { serviceUnavailable } from '@/shared/api/errorMessage';
import { nativeServiceErrors } from '@/features/agents/creation/executionErrors';
export type Pin={id:string;revision:string};
export type Definition={schemaVersion:'agent-definition/1';name:string;entryMemberKey:string;members:{key:string;name:string;model:Pin|null;systemPrompt:string;parameters:Record<string,number>;skills:Pin[];mcpBindings:Pin[];allowTargets:string[]}[];limits:{maxIterations:number;timeoutMs:number}};
export type Configuration={id:string;revision:string;definition:Definition;contentSha256:string;createdAt:string};
export type Session={runner?:string;id:string;agentId:string;configurationRevision:string;officialSessionId:string;officialRuntimeSessionId:string;engine:string};
export type Event={id:string|number;seq:string;type?:string;eventType?:string;createdAt?:string|number;occurredAt?:string;occurred_at?:string|number;runId?:string;spanId?:string;parentSpanId?:string;instanceId?:string;content?:string;payload?:Record<string,unknown>;frameworkMeta?:Record<string,unknown>;toolName?:string;toolInput?:unknown;toolOutput?:unknown};
export type Evidence={session:Session;configuration:Configuration;officialEvents:Event[];runtimeEvents:Event[]};
export type Resources={models:(Pin&{name:string})[];mcpBindings:(Pin&{name:string;tools:string[]})[]};
const errors:Record<string,string>={...nativeServiceErrors,MODEL_REQUIRED:'请选择模型后再运行',INSTRUCTIONS_REQUIRED:'请填写指令后再运行',REVISION_CONFLICT:'配置已被修改，请先保留当前输入再重新加载',DELIVERY_RESULT_UNKNOWN:'提交结果尚未确认，请查看原运行；系统没有自动重发。',SESSION_PROVISIONING_RESULT_UNKNOWN:'会话创建结果尚未确认，请检查执行服务。',RESOURCE_VERSION_NOT_AUTHORIZED:'当前配置无权使用该资源版本',UNAUTHENTICATED:'登录状态不可用',OFFICIAL_SERVICE_NOT_CONFIGURED:'执行服务尚未接入',MULTI_AGENT_INTEGRATION_PENDING:'当前执行入口尚不支持多成员',RESOURCE_INTEGRATION_PENDING:'当前执行入口尚未接入所选资源'};
export async function api<T>(path:string,method='GET',body?:unknown,key?:string,signal?:AbortSignal):Promise<T>{
 const timeout=AbortSignal.timeout(90000);
 const response=await fetch('/v2'+path,{method,headers:{'Content-Type':'application/json','X-Studio-Request':'1','X-Studio-Controlled-Entry':'1',...(key?{'Idempotency-Key':key}:{})},body:body===undefined?undefined:JSON.stringify(body),signal:signal?AbortSignal.any([signal,timeout]):timeout});
 if (!response.ok) {
   const result = await response.json().catch(() => null);
   const code = result?.error ?? result?.code;
   throw new Error(typeof code === 'string' && Object.hasOwn(errors, code) ? errors[code] : serviceUnavailable);
 }
 return response.json() as Promise<T>;
}
export const key=()=>crypto.randomUUID();
