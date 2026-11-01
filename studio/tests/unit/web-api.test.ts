import { afterEach, expect, test, vi } from 'vitest';
import { api, post } from '../../apps/web/src/api';
afterEach(()=>vi.unstubAllGlobals());
test('无请求体的删除不声明空JSON，但仍携带写请求保护头',async()=>{
  const fetch=vi.fn().mockResolvedValue(new Response('{}',{status:200}));vi.stubGlobal('fetch',fetch);
  await api('/me/avatar',{method:'DELETE'});
  const init=fetch.mock.calls[0][1] as RequestInit,headers=new Headers(init.headers);
  expect(headers.has('Content-Type')).toBe(false);expect(headers.get('X-Studio-Request')).toBe('1');expect(init.credentials).toBe('same-origin');
});
test('有JSON请求体的写操作仍声明JSON',async()=>{
  const fetch=vi.fn().mockResolvedValue(new Response('{}',{status:200}));vi.stubGlobal('fetch',fetch);
  await post('/auth/logout');const init=fetch.mock.calls[0][1] as RequestInit;
  expect(new Headers(init.headers).get('Content-Type')).toBe('application/json');expect(init.body).toBe('{}');
});
