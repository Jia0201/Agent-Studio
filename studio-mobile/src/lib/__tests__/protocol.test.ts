import {describe,it,expect} from 'vitest';
import {allowedParentOrigins,isTrustedBootstrap,parentOriginForUrl} from '../protocol';
describe('H5 ticket handshake trust boundary',()=>{
 const host={} as Window,other={} as Window,origin='http://127.0.0.1:5180',nonce='nonce-per-page';
 const valid={origin,source:host,data:{type:'agent-studio.h5.bootstrap',protocolVersion:1,nonce,ticket:'one-time-controlled-ticket'}};
 it('requires exact trusted host, origin, protocol and nonce',()=>{expect(isTrustedBootstrap(valid,host,origin,nonce)).toBe(true);for(const change of [{source:other},{source:null},{origin:'https://attacker.invalid'},{data:{...valid.data,nonce:'another'}},{data:{...valid.data,protocolVersion:2}},{data:{...valid.data,ticket:''}},{data:{...valid.data,type:'bootstrap'}},{data:null}])expect(isTrustedBootstrap({...valid,...change},host,origin,nonce)).toBe(false);});
 it('only admits explicit complete HTTP origins; ignores wildcards, paths and opaque origins',()=>{expect([...allowedParentOrigins(`${origin},https://studio.example,*,null,http://localhost:5180/path,data:text/plain,x`)]).toEqual([origin,'https://studio.example']);});
 it('URL may choose an allowlisted parent origin but may not override trust',()=>{const allowed=allowedParentOrigins(origin);expect(parentOriginForUrl('',allowed)).toBe(origin);expect(parentOriginForUrl('?parentOrigin=https://attacker.invalid',allowed)).toBeNull();expect(parentOriginForUrl('?parentOrigin='+encodeURIComponent(origin),allowed)).toBe(origin);expect(parentOriginForUrl('',new Set())).toBeNull();});
});
