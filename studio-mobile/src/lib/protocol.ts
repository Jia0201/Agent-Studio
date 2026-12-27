import type {H5PreviewMessage} from '@agent-studio/contracts/h5-control';
export const PROTOCOL_VERSION=1 as const;
export function allowedParentOrigins(value:string):Set<string>{
  const origins=new Set<string>();
  for(const raw of value.split(',').map(v=>v.trim()).filter(Boolean)){try{const url=new URL(raw);if(!['https:','http:'].includes(url.protocol)||url.origin!==raw||url.username||url.password)continue;origins.add(url.origin);}catch{}}
  return origins;
}
export function parentOriginForUrl(search:string,allowed:Set<string>):string|null{
  const selected=new URLSearchParams(search).get('parentOrigin');
  return selected?allowed.has(selected)?selected:null:allowed.values().next().value??null;
}

export function isTrustedPreview(
  event: Pick<MessageEvent,'origin'|'source'|'data'>, parent: Window, origin: string,
  nonce: string, experienceId: string | undefined
): event is MessageEvent<H5PreviewMessage> {
  const data = event.data;
  if (event.source !== parent || event.origin !== origin || data?.type !== 'agent-studio.h5.preview-access'
      || data.protocolVersion !== PROTOCOL_VERSION || data.nonce !== nonce) return false;
  const access = data.access;
  return !!access && access.experienceId === experienceId
    && typeof access.accessToken === 'string' && /^[a-f0-9]{64}$/.test(access.accessToken)
    && typeof access.expiresAt === 'string' && typeof access.presentation?.homeId === 'string'
    && !!access.presentation.document && typeof access.presentation.document === 'object';
}
