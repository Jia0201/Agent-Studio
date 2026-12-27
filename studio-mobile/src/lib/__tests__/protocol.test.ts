import {describe,it,expect} from 'vitest';
import {isTrustedPreview,allowedParentOrigins,parentOriginForUrl} from '../protocol';
describe('H5 handshake trust boundary',()=>{
 const host={} as Window,other={} as Window,origin='http://127.0.0.1:5180',nonce='nonce-per-page';
 it('accepts direct access only from this parent, page, and preview',()=>{
   const access={experienceId:'exp',accessToken:'a'.repeat(64),expiresAt:'2099-01-01',presentation:{homeId:'h',document:{}}};
   const data={type:'agent-studio.h5.preview-access',protocolVersion:1,nonce,access};
   const event={origin,source:host,data};
   expect(isTrustedPreview(event,host,origin,nonce,'exp')).toBe(true);
   expect(isTrustedPreview(event,host,origin,nonce,undefined)).toBe(false);
   for (const change of [{source:other},{origin:'https://other.invalid'},{data:{...data,type:'agent-studio.h5.bootstrap'}},
     {data:{...data,nonce:'wrong'}},{data:{...data,protocolVersion:2}},
     {data:{...data,access:{...access,experienceId:'another'}}},
     {data:{...data,access:{...access,accessToken:''}}},{data:{...data,access:{...access,presentation:null}}}])
     expect(isTrustedPreview({...event,...change},host,origin,nonce,'exp')).toBe(false);
 });
 it('only admits explicit complete HTTP origins; ignores wildcards, paths and opaque origins',()=>{expect([...allowedParentOrigins(`${origin},https://studio.example,*,null,http://localhost:5180/path,data:text/plain,x`)]).toEqual([origin,'https://studio.example']);});
 it('URL may choose an allowlisted parent origin but may not override trust',()=>{const allowed=allowedParentOrigins(origin);expect(parentOriginForUrl('',allowed)).toBe(origin);expect(parentOriginForUrl('?parentOrigin=https://attacker.invalid',allowed)).toBeNull();expect(parentOriginForUrl('?parentOrigin='+encodeURIComponent(origin),allowed)).toBe(origin);expect(parentOriginForUrl('',new Set())).toBeNull();});
});
