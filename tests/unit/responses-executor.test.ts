import { describe, expect, it, vi } from 'vitest';
import { execute, type ExecutorEvent } from '../../packages/model-executor';
import { snapshot, loadAsset } from '../fixtures/snapshot';
const transport=vi.hoisted(()=>({fetch:vi.fn()}));
vi.mock('../../packages/model-executor/network',async original=>({...await original<object>(),safeFetch:transport.fetch}));
describe('Responses 模型实验序列化与流式返回：受控传输',()=>{
  it('完整 URL、单系统提示词、温度零值、参数转换与原始用量',async()=>{
    const usage={input_tokens:3,output_tokens:4,total_tokens:7};
    transport.fetch.mockResolvedValueOnce({response:new Response(`data: ${JSON.stringify({type:'response.output_text.delta',delta:'受控结果'})}\n\ndata: ${JSON.stringify({type:'response.completed',response:{usage}})}\n\n`),close:vi.fn()});
    const events:ExecutorEvent[]=[];
    for await(const event of execute({snapshot:snapshot({protocol:'openai',endpoint:{addressMode:'full-url',adapter:'openai-responses',requestUrl:'https://example.com/exact-entry',timeoutMs:30000},parameters:{system:'只使用本次提示词',temperature:0,max_tokens:80,reasoning_effort:'low'},messages:[{role:'user',content:'用户输入'},{role:'assistant',content:'已有回复'}]}),secret:'fixture-secret',signal:AbortSignal.timeout(5000),mockEnabled:false,loadAsset}))events.push(event);
    const [url,init]=transport.fetch.mock.lastCall!;expect(url).toBe('https://example.com/exact-entry');expect(JSON.parse(init.body)).toMatchObject({instructions:'只使用本次提示词',temperature:0,max_output_tokens:80,reasoning:{effort:'low'},store:false,input:[{role:'user',content:[{type:'input_text',text:'用户输入'}]},{role:'assistant',content:[{type:'output_text',text:'已有回复'}]}]});
    expect(JSON.parse(init.body).messages).toBeUndefined();expect(JSON.parse(init.body).max_tokens).toBeUndefined();
    expect(events).toContainEqual({type:'delta',text:'受控结果'});expect(events.find(e=>e.type==='usage')).toMatchObject({raw:usage});expect(JSON.stringify(events)).not.toContain('fixture-secret');
  });
  it('失败或达到上游限制时保留已返回内容，不重复发送请求',async()=>{
    transport.fetch.mockClear();transport.fetch.mockResolvedValueOnce({response:new Response('data: {"type":"response.output_text.delta","delta":"已生成部分"}\n\ndata: {"type":"response.incomplete","response":{"usage":{"output_tokens":2}}}\n\n'),close:vi.fn()});
    const events:ExecutorEvent[]=[];let error:unknown;
    try{for await(const event of execute({snapshot:snapshot({protocol:'openai',endpoint:{addressMode:'full-url',adapter:'openai-responses',requestUrl:'https://example.com/responses',timeoutMs:30000}}),secret:'fixture-secret',signal:AbortSignal.timeout(5000),mockEnabled:false,loadAsset}))events.push(event);}catch(e){error=e;}
    expect(error).toMatchObject({code:'PROVIDER_INCOMPLETE'});expect(events).toContainEqual({type:'delta',text:'已生成部分'});expect(transport.fetch).toHaveBeenCalledTimes(1);
  });
});
