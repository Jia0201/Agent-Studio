import { createCipheriv, createDecipheriv, createHash, createHmac, randomBytes, timingSafeEqual } from 'node:crypto';
import type { Json } from '../contracts/index';

export class AppError extends Error { constructor(public statusCode:number, message:string, public code='INVALID_REQUEST',public retryAfterMs?:number){super(message);} }
export const sha256=(value:string|Buffer)=>createHash('sha256').update(value).digest('hex');
export const hmac=(secret:string,value:string)=>createHmac('sha256',secret).update(value).digest('hex');
export const token=()=>randomBytes(32).toString('hex');
export function equal(a:string,b:string){const x=Buffer.from(a),y=Buffer.from(b);return x.length===y.length&&timingSafeEqual(x,y);}
export function encrypt(value:string,key:string){const iv=randomBytes(12),cipher=createCipheriv('aes-256-gcm',Buffer.from(key,'hex'),iv);const body=Buffer.concat([cipher.update(value,'utf8'),cipher.final()]);return ['v1',iv.toString('base64'),cipher.getAuthTag().toString('base64'),body.toString('base64')].join('.');}
export function decrypt(value:string,key:string){const [version,iv,tag,body]=value.split('.');if(version!=='v1'||!iv||!tag||!body)throw new AppError(500,'凭据无法解密');const d=createDecipheriv('aes-256-gcm',Buffer.from(key,'hex'),Buffer.from(iv,'base64'));d.setAuthTag(Buffer.from(tag,'base64'));return Buffer.concat([d.update(Buffer.from(body,'base64')),d.final()]).toString('utf8');}
const sensitive=/authorization|cookie|password|secret|api[_-]?key|access[_-]?token|refresh[_-]?token|signature|credential|x-goog-api-key|^sig$|^googleaccessid$/i;
export function redact(value:unknown,secrets:string[]=[]):Json {
  if(typeof value==='string'){
    let s=value;for(const secret of secrets.filter(s=>s.length>=4))s=s.split(secret).join('[已脱敏]');
    s=s.replace(/(Bearer\s+)[^\s"',}]+/gi,'$1[已脱敏]').replace(/((?:api[_-]?key|access[_-]?token|refresh[_-]?token|token|secret|password|sig|signature|GoogleAccessId|X-Amz-[^=&\s]+|X-Goog-(?:Credential|Signature))=)[^&\s"']+/gi,'$1[已脱敏]');
    return s.replace(/(https?:\/\/)[^/@\s]+:[^/@\s]+@/g,'$1[已脱敏]@');
  }
  if(Array.isArray(value))return value.map(x=>redact(x,secrets));
  if(value&&typeof value==='object')return Object.fromEntries(Object.entries(value).map(([k,v])=>[k,sensitive.test(k)?'[已脱敏]':redact(v,secrets)]));
  if(typeof value==='bigint')return value.toString();
  return value===undefined?null:value as Json;
}
export function csvCell(value:unknown){let s=value==null?'未提供':String(value);const first=[...s].find(c=>c.charCodeAt(0)>31&&!/\s/.test(c))??'';if('=+@-'.includes(first)&&first)s="'"+s;return '"'+s.replaceAll('"','""')+'"';}
export function normalizePhone(value:string){const n=value.replace(/[\s-]/g,'').replace(/^\+86/,'');if(!/^1\d{10}$/.test(n))throw new AppError(400,'请输入有效的中国大陆手机号');return '+86'+n;}

/** 延迟最多最长秘密长度的尾部，匹配成功后才输出，禁止先泄漏再补救。 */
export function createSecretStreamFilter(secrets:string[]){
  const patterns=[...new Set(secrets.filter(Boolean))].sort((a,b)=>b.length-a.length);
  const longest=Math.max(1,...patterns.map(s=>s.length));let buffer='',ended=false;
  const drain=(final:boolean)=>{
    const limit=final?buffer.length:Math.max(0,buffer.length-longest+1);let position=0,output='';
    while(position<limit){
      const found=patterns.find(secret=>buffer.startsWith(secret,position));
      if(found){output+='[已脱敏]';position+=found.length;continue;}
      const point=buffer.codePointAt(position)!,width=point>0xffff?2:1;
      // 即使传入者将代理项拆分，也不在输出分片中拆开完整 Unicode 码点。
      if(!final&&position+width>limit)break;
      if(!final&&width===1&&point>=0xd800&&point<=0xdbff&&position===buffer.length-1)break;
      output+=buffer.slice(position,position+width);position+=width;
    }
    buffer=buffer.slice(position);return output;
  };
  return {
    write(value:string){if(ended)throw new Error('秘密过滤流已结束');buffer+=value;return drain(false);},
    end(){if(ended)return '';ended=true;return drain(true);},
  };
}
