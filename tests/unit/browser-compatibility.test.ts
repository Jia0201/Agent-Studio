import { describe,expect,it } from 'vitest';
import { clientUuid } from '../../apps/web/src/uuid';
import { isPotentiallyTrustworthyOrigin } from '../../packages/domain/env';

const uuidV4=/^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/;

describe('HTTP IP 部署浏览器兼容',()=>{
  it('优先使用浏览器原生 randomUUID',()=>expect(clientUuid({randomUUID:()=> '10000000-0000-4000-8000-000000000001'})).toBe('10000000-0000-4000-8000-000000000001'));
  it('randomUUID 缺失时通过 getRandomValues 生成合法 UUID v4',()=>{
    const value=clientUuid({getRandomValues:array=>{const bytes=array as unknown as Uint8Array;for(let i=0;i<bytes.length;i++)bytes[i]=i;return array;}});
    expect(value).toMatch(uuidV4);
  });
  it('Web Crypto 完全不可用时仍生成非安全用途的合法幂等 UUID',()=>expect(clientUuid(null)).toMatch(uuidV4));
  it('普通 HTTP IP 不是可信 Origin，本机和 HTTPS 是可信 Origin',()=>{
    expect(isPotentiallyTrustworthyOrigin('http://192.0.2.10:3100')).toBe(false);
    expect(isPotentiallyTrustworthyOrigin('http://localhost:3100')).toBe(true);
    expect(isPotentiallyTrustworthyOrigin('https://studio.example')).toBe(true);
  });
});
