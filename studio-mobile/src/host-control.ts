import {isH5Command,type H5Command,type H5Notice,H5_PROTOCOL_VERSION} from '@agent-studio/contracts/h5-control';
export type HostConnection={host:Window;origin:string;nonce:string};
export function trustedCommand(event:Pick<MessageEvent,'source'|'origin'|'data'>,connection:HostConnection):H5Command|null{return event.source===connection.host&&event.origin===connection.origin&&isH5Command(event.data)&&event.data.nonce===connection.nonce?event.data:null;}
type WithoutEnvelope<T>=T extends unknown?Omit<T,'protocolVersion'|'nonce'>:never;
export function notifyHost(connection:HostConnection|undefined,event:WithoutEnvelope<H5Notice>){connection?.host.postMessage({...event,protocolVersion:H5_PROTOCOL_VERSION,nonce:connection.nonce},connection.origin);}
export type EntryPolicy={experienceId:string;accessMode:'public'|'customer';name:string;embedOrigins:string[]};
export async function entryPolicy(publicId:string):Promise<EntryPolicy>{
 if(!/^[0-9a-f-]{36}$/i.test(publicId))throw new Error('体验地址无效。');
 const response=await fetch(`/api/mobile/experiences/${publicId}/entry`,{credentials:'omit',signal:AbortSignal.timeout(15000)});const value=await response.json();
 if(!response.ok)throw new Error('该体验已下线或暂时不可用。');
 if(value.experienceId!==publicId||!['public','customer'].includes(value.accessMode)||!Array.isArray(value.embedOrigins)||value.embedOrigins.some((o:unknown)=>typeof o!=='string'||!/^https?:\/\//.test(o)))throw new Error('体验入口配置无效。');return value;
}
