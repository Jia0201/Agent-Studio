export const PROTOCOL_VERSION=1 as const;
export type Bootstrap={type:'agent-studio.h5.bootstrap';protocolVersion:1;nonce:string;ticket:string};
export function allowedParentOrigins(value:string):Set<string>{
  const origins=new Set<string>();
  for(const raw of value.split(',').map(v=>v.trim()).filter(Boolean)){try{const url=new URL(raw);if(!['https:','http:'].includes(url.protocol)||url.origin!==raw||url.username||url.password)continue;origins.add(url.origin);}catch{}}
  return origins;
}
export function parentOriginForUrl(search:string,allowed:Set<string>):string|null{
  const selected=new URLSearchParams(search).get('parentOrigin');
  return selected?allowed.has(selected)?selected:null:allowed.values().next().value??null;
}
export function isTrustedBootstrap(event:Pick<MessageEvent,'origin'|'source'|'data'>,parent:Window,origin:string,nonce:string):event is MessageEvent<Bootstrap>{
  const data=event.data;
  return event.source===parent&&event.origin===origin&&data?.type==='agent-studio.h5.bootstrap'&&data.protocolVersion===PROTOCOL_VERSION&&data.nonce===nonce&&typeof data.ticket==='string'&&data.ticket.length>0&&data.ticket.length<=8192;
}
