/** Commands carry only session navigation. Consumer APIs still enforce ownership. */
export const H5_PROTOCOL_VERSION=1 as const;
export type H5Command={protocolVersion:1;nonce:string;requestId:string}&(
  {type:'agent-studio.h5.new-session'}|{type:'agent-studio.h5.select-session';sessionId:string});
export type H5Notice={protocolVersion:1;nonce:string}&(
  {type:'agent-studio.h5.ack';requestId:string;status:'ok'|'rejected';code?:string}|
  {type:'agent-studio.h5.session-changed';sessionId:string|null}|
  {type:'agent-studio.h5.run-changed';sessionId:string;runId:string|null;status?:string}|
  {type:'agent-studio.h5.authorization-expired';code:string});
export function isH5Command(value:unknown):value is H5Command{
  if(!value||typeof value!=='object'||Array.isArray(value))return false;
  const v=value as Record<string,unknown>;
  if(v.protocolVersion!==1||typeof v.nonce!=='string'||!/^[A-Za-z0-9_-]{16,128}$/.test(v.nonce)||typeof v.requestId!=='string'||!/^[A-Za-z0-9_-]{1,64}$/.test(v.requestId))return false;
  const keys=['type','protocolVersion','nonce','requestId'];
  if(v.type==='agent-studio.h5.select-session'){keys.push('sessionId');if(typeof v.sessionId!=='string'||!/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(v.sessionId))return false;}
  else if(v.type!=='agent-studio.h5.new-session')return false;
  return Object.keys(v).every(k=>keys.includes(k));
}
