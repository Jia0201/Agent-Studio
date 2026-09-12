import { lookup } from 'node:dns/promises';
import ipaddr from 'ipaddr.js';
import { Agent, fetch as undiciFetch, type RequestInit } from 'undici';
import { AppError } from '../domain/security';
import type { ByteStream } from './sse';

export const MAX_ASSET_BYTES=32*1024*1024;
export function isPublicIp(ip:string){try{const a=ipaddr.process(ip);return a.range()==='unicast';}catch{return false;}}
export async function validateUrl(value:string,mock=false){
  const u=new URL(value);
  const localMock=mock&&u.hostname==='127.0.0.1'&&u.port==='4319'&&u.protocol==='http:';
  if(u.username||u.password||(!localMock&&u.protocol!=='https:'))throw new AppError(400,'厂商与资产地址必须是无内嵌凭据的 HTTPS 地址');
  const addresses=await lookup(u.hostname,{all:true});
  if(!addresses.length||(!localMock&&addresses.some(a=>!isPublicIp(a.address))))throw new AppError(400,'禁止访问内网或保留地址');
  return {url:u,addresses};
}
export async function safeFetch(value:string,options:RequestInit={},mock=false,redirects=0){
  const {url,addresses}=await validateUrl(value,mock);
  const agent=new Agent({connect:{lookup:(_hostname,opts,cb)=>{if(opts.all)cb(null,addresses);else cb(null,addresses[0].address,addresses[0].family);}}});
  let closing:Promise<void>|undefined;const close=()=>closing??=agent.close();
  try{
    const response=await undiciFetch(url,{...options,dispatcher:agent,redirect:'manual'});
    if(response.status>=300&&response.status<400){
      await response.body?.cancel();await close();
      // 携带厂商鉴权的调用不跟随重定向；无鉴权资产每跳重新解析并固定 DNS。
      if(options.headers||options.method==='POST'||redirects>=3)throw new AppError(502,'上游重定向已拒绝');
      const to=response.headers.get('location');if(!to)throw new AppError(502,'上游重定向缺少地址');
      return safeFetch(new URL(to,url).toString(),options,mock,redirects+1);
    }
    return {response,close};
  }catch(e){await close().catch(()=>{});throw e;}
}
export async function limitedBody(response:{body:ByteStream|null},limit=MAX_ASSET_BYTES){
  if(!response.body)throw new AppError(502,'上游返回空内容');
  const reader=response.body.getReader(), chunks:Uint8Array[]=[];let size=0;
  try{while(true){const r=await reader.read();if(r.done)break;if(!r.value)continue;size+=r.value.length;if(size>limit)throw new AppError(413,'内容超出大小限制');chunks.push(r.value);}}finally{await reader.cancel().catch(()=>{});}
  if(!size)throw new AppError(502,'上游返回空内容');return Buffer.concat(chunks);
}
