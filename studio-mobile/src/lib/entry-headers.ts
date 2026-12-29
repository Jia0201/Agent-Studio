import type {IncomingMessage,ServerResponse} from 'node:http';
import {allowedParentOrigins} from './protocol.ts';
import {experienceNotFound, serviceUnavailable} from './feedback.ts';

const BASE_CSP =
  "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; " +
  "img-src 'self' blob: data:; font-src 'self' data:; connect-src 'self'; " +
  "object-src 'none'; base-uri 'none'; form-action 'self'";

const ENCODED_UNSAFE_PATH = /%(?:2e|2f|5c|00)|[\\;\0]|\/\/|(?:^|\/)\.\.?(?:\/|$)/i;

/** Parse an origin-form request target strictly without dot-segment or encoded separator differentials. */
export function parseStrictPath(rawUrl: string | undefined): { pathname: string; search: string } | null {
  const raw = rawUrl ?? '/';
  if (!raw.startsWith('/') || raw.startsWith('//')) return null;
  const hashIdx = raw.indexOf('#');
  const withoutHash = hashIdx >= 0 ? raw.slice(0, hashIdx) : raw;
  const queryIdx = withoutHash.indexOf('?');
  const pathname = queryIdx >= 0 ? withoutHash.slice(0, queryIdx) : withoutHash;
  const search = queryIdx >= 0 ? withoutHash.slice(queryIdx) : '';
  if (ENCODED_UNSAFE_PATH.test(pathname)) return null;
  try {
    const decoded = decodeURIComponent(pathname);
    if (decoded.includes('\\') || decoded.includes('\0') || /(?:^|\/)\.\.?(?:\/|$)/.test(decoded)) {
      return null;
    }
  } catch {
    return null;
  }
  return { pathname, search };
}

function cspHeader(ancestors: string): string {
  return `${BASE_CSP}; frame-ancestors ${ancestors}`;
}

function denyEntry(res: ServerResponse, status: number) {
  res.statusCode = status === 404 ? 404 : status === 400 ? 400 : 503;
  res.setHeader('Content-Type', 'text/plain; charset=utf-8');
  res.end(status === 404 ? experienceNotFound : serviceUnavailable);
}

/** Resolve only a server-owned public ID. Browser query parameters never select CSP ancestors. */
export function entryHeaders(apiTarget:string,previewOrigins:Set<string>,transport:typeof fetch=fetch){
  const target=new URL(apiTarget);if(!['http:','https:'].includes(target.protocol)||target.username||target.password||target.search||target.hash)throw new Error('Invalid mobile API target');
  return async(req:IncomingMessage,res:ServerResponse,next:()=>void)=>{
    res.setHeader('Referrer-Policy','no-referrer');res.setHeader('X-Content-Type-Options','nosniff');
    const parsed=parseStrictPath(req.url);
    if(!parsed){
      res.setHeader('Cache-Control','no-store');
      res.setHeader('Content-Security-Policy',cspHeader("'none'"));
      return denyEntry(res,400);
    }
    const path=parsed.pathname;
    if(path.startsWith('/api/')){next();return;}
    const match=/^\/e\/([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})\/?$/.exec(path);
    let origins=previewOrigins;
    if(path.toLowerCase().startsWith('/e/')){
      res.setHeader('Cache-Control','no-store');res.setHeader('Content-Security-Policy',cspHeader("'none'"));
      if(!match)return denyEntry(res,404);
      const id=match[1];
      try{const response=await transport(new URL(`/api/mobile/experiences/${id}/entry`,target),{headers:{Accept:'application/json'},redirect:'error',signal:AbortSignal.timeout(10000)});
        if(!response.ok)return denyEntry(res,response.status);
        const policy=await response.json();if(policy.experienceId!==id||policy.accessMode!=='public'||!Array.isArray(policy.embedOrigins)||policy.embedOrigins.some((v:unknown)=>typeof v!=='string'))throw new Error('Invalid entry policy');
        origins=allowedParentOrigins(policy.embedOrigins.join(','));if(origins.size!==new Set(policy.embedOrigins).size)throw new Error('Invalid entry origins');
      }catch{return denyEntry(res,503);}
    }
    res.setHeader('Content-Security-Policy',cspHeader(origins.size?[...origins].join(' '):"'none'"));next();
  };
}
