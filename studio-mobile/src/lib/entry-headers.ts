import type {IncomingMessage,ServerResponse} from 'node:http';
import {allowedParentOrigins} from './protocol.ts';
import {experienceNotFound, serviceUnavailable} from './feedback.ts';

function denyEntry(res: ServerResponse, status: number) {
  res.statusCode = status === 404 ? 404 : 503;
  res.setHeader('Content-Type', 'text/plain; charset=utf-8');
  res.end(status === 404 ? experienceNotFound : serviceUnavailable);
}

/** Resolve only a server-owned public ID. Browser query parameters never select CSP ancestors. */
export function entryHeaders(apiTarget:string,previewOrigins:Set<string>,transport:typeof fetch=fetch){
  const target=new URL(apiTarget);if(!['http:','https:'].includes(target.protocol)||target.username||target.password||target.search||target.hash)throw new Error('Invalid mobile API target');
  return async(req:IncomingMessage,res:ServerResponse,next:()=>void)=>{
    const path=(req.url??'/').split('?')[0];if(path.startsWith('/api/')){next();return;}
    res.setHeader('Referrer-Policy','no-referrer');res.setHeader('X-Content-Type-Options','nosniff');
    const match=/^\/e\/([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})\/?$/i.exec(path);
    let origins=previewOrigins;
    if(path.startsWith('/e/')){
      res.setHeader('Cache-Control','no-store');res.setHeader('Content-Security-Policy',"frame-ancestors 'none'");
      if(!match)return denyEntry(res,404);
      try{const response=await transport(new URL(`/api/mobile/experiences/${match[1]}/entry`,target),{headers:{Accept:'application/json'},redirect:'error',signal:AbortSignal.timeout(10000)});
        if(!response.ok)return denyEntry(res,response.status);
        const policy=await response.json();if(policy.experienceId!==match[1]||!['public','customer'].includes(policy.accessMode)||!Array.isArray(policy.embedOrigins)||policy.embedOrigins.some((v:unknown)=>typeof v!=='string'))throw new Error('Invalid entry policy');
        origins=allowedParentOrigins(policy.embedOrigins.join(','));if(origins.size!==new Set(policy.embedOrigins).size)throw new Error('Invalid entry origins');
      }catch{return denyEntry(res,503);}
    }
    res.setHeader('Content-Security-Policy',`frame-ancestors ${origins.size?[...origins].join(' '):"'none'"}`);next();
  };
}
