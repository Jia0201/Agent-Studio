import { describe, expect, it } from 'vitest';
import { parseSSE } from '../../packages/model-executor/sse';
import { isPublicIp, limitedBody, validateUrl } from '../../packages/model-executor/network';
import { objectKey, storageDate, MinioStorage } from '../../packages/domain/storage';
import type { Env } from '../../packages/domain/env';

const bytes=(chunks:Uint8Array[])=>new ReadableStream<Uint8Array>({start(controller){for(const chunk of chunks)controller.enqueue(chunk);controller.close();}});
const collect=async<T>(source:AsyncIterable<T>)=>{const result:T[]=[];for await(const value of source)result.push(value);return result;};
const ids={accountId:'10000000-0000-4000-8000-000000000001',sessionId:'10000000-0000-4000-8000-000000000002',assetId:'10000000-0000-4000-8000-000000000003'};
const keyInput={...ids,environment:'test' as const,date:'2026-09-08',category:'images' as const,ext:'png'};

describe('流边界与存储路径纯单元测试',()=>{
  it('CHAT-01 SSE中文emoji按单字节分片和CRLF边界完整恢复',async()=>{
    const raw=Buffer.from(':心跳\r\nid: event-1\r\nevent: delta\r\ndata: 你好🌍\r\ndata: 第二行\r\n\r\n');
    expect(await collect(parseSSE(bytes([...raw].map(x=>Uint8Array.of(x)))))).toEqual([{event:'delta',id:'event-1',data:'你好🌍\n第二行'}]);
  });
  it('CHAT-02 非法UTF8拒绝替换字符掩盖损坏',async()=>expect(collect(parseSSE(bytes([Uint8Array.of(0xff)])))).rejects.toThrow());
  it('ASSET-01 SSE完整巨型事件同样受尺寸上限约束',async()=>expect(collect(parseSSE(bytes([Buffer.from('data: '+'x'.repeat(2*1024*1024)+'\n\n')])))).rejects.toThrow('超出'));
  it('ASSET-01 内容下载按实际字节限流，空内容不能成功',async()=>{
    await expect(limitedBody({body:bytes([Buffer.from('12'),Buffer.from('34')])},3)).rejects.toThrow('超出');
    await expect(limitedBody({body:bytes([])})).rejects.toThrow('空内容');
    await expect(limitedBody({body:null})).rejects.toThrow('空内容');
    expect(await limitedBody({body:bytes([Buffer.from('12'),Buffer.from('34')])},4)).toEqual(Buffer.from('1234'));
  });
  it.each(['127.0.0.1','0.0.0.0','10.1.2.3','172.16.0.1','192.168.1.2','169.254.169.254','100.64.0.1','224.0.0.1','255.255.255.255','::1','::','fc00::1','fe80::1','::ffff:127.0.0.1','非地址'])('ASSET-02 禁止内网、保留与映射地址 %s',ip=>expect(isPublicIp(ip)).toBe(false));
  it.each(['8.8.8.8','1.1.1.1','2606:4700:4700::1111'])('ASSET-02 公网IP识别 %s',ip=>expect(isPublicIp(ip)).toBe(true));
  it('ASSET-02 AUTH-08 Mock仅允许明确启用后的唯一环回端口',async()=>{
    await expect(validateUrl('http://127.0.0.1:4319/v1',false)).rejects.toThrow();
    await expect(validateUrl('http://127.0.0.1:4320/v1',true)).rejects.toThrow();
    await expect(validateUrl('http://localhost:4319/v1',true)).rejects.toThrow();
    await expect(validateUrl('http://user:secret@127.0.0.1:4319/v1',true)).rejects.toThrow();
    expect((await validateUrl('http://127.0.0.1:4319/v1',true)).addresses).toEqual([{address:'127.0.0.1',family:4}]);
    await expect(validateUrl('https://127.0.0.1/v1')).rejects.toThrow('内网');
  });
  it('ASSET-01 存储路径包含环境、账号、会话、上海日期、类别和资产ID',()=>expect(objectKey(keyInput)).toBe(`test/accounts/${ids.accountId}/sessions/${ids.sessionId}/2026-09-08/images/${ids.assetId}.png`));
  it('ASSET-01 跨越上海午夜正确切换日期且同日UTC日期不能直接复用',()=>{
    expect(storageDate(new Date('2026-09-08T15:59:59.999Z'))).toBe('2026-09-08');expect(storageDate(new Date('2026-09-08T16:00:00.000Z'))).toBe('2026-09-09');
  });
  it.each([{accountId:'../../prod'},{sessionId:'不合法'},{assetId:'-'.repeat(36)},{ext:'../png'},{category:'../images'},{environment:'../prod'},{date:'2026-99-99'},{date:'2026-02-30'}])('ASSET-01 运行期拒绝路径穿越、伪UUID与无效日期 %s',override=>expect(()=>objectKey({...keyInput,...override} as never)).toThrow());
  it('ASSET-04 账号与会话任一变化生成完全不同对象路径',()=>{
    expect(objectKey({...keyInput,accountId:'20000000-0000-4000-8000-000000000001'})).not.toBe(objectKey(keyInput));expect(objectKey({...keyInput,sessionId:'20000000-0000-4000-8000-000000000002'})).not.toBe(objectKey(keyInput));
  });
  it('ASSET-03 ENV-04 缺失MinIO配置明确失败不回退本地',async()=>{const store=new MinioStorage({APP_ENV:'test'} as Env);await expect(store.ready()).rejects.toMatchObject({code:'STORAGE_UNAVAILABLE'});await expect(store.read(objectKey(keyInput),'bytes=0-2,4-8')).rejects.toMatchObject({statusCode:416});store.close();});
});
