import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { fileTypeFromBuffer } from 'file-type';
import sharp from 'sharp';
import { buildDashScopeBody, execute, pollVideo, resolveEndpoint, serializeChatParameters, validateCapabilities, type ExecutorEvent, type ExecutionContext } from '../../packages/model-executor/index';
import { safeFetch, limitedBody } from '../../packages/model-executor/network';
import { normalizeUsage } from '../../packages/domain/usage';
import type { Snapshot } from '../../packages/contracts/index';
import { startMockProvider } from '../fixtures/mock-provider';
import { snapshot, loadAsset } from '../fixtures/snapshot';
import { png, wav, mp4 } from '../fixtures/media';

type AssetEvent = Extract<ExecutorEvent, {type:'asset'}>;
type Outcome = { events: ExecutorEvent[]; assets: AssetEvent[]; text: string; error?: unknown };
const context=(overrides:Partial<Snapshot>={}, signal=AbortSignal.timeout(5000)):ExecutionContext=>({snapshot:snapshot(overrides),secret:'mock-contract-secret-only',signal,mockEnabled:true,loadAsset});
async function collect(ctx:ExecutionContext):Promise<Outcome> {
  const events:ExecutorEvent[]=[], assets:AssetEvent[]=[];let text='';
  try { for await (const event of execute(ctx)) {
    events.push(event);if(event.type==='delta')text+=event.text;
    if(event.type==='asset') { if(event.stream) { const chunks:Buffer[]=[];for await(const bytes of event.stream)chunks.push(Buffer.from(bytes));event.bytes=Buffer.concat(chunks); } assets.push(event); }
  } return {events,assets,text}; } catch(error) { return {events,assets,text,error}; }
}
let mock:Awaited<ReturnType<typeof startMockProvider>>;
beforeAll(async()=>{mock=await startMockProvider();});
afterAll(async()=>{await mock.close();});

describe('HTTP 适配器契约：仅127.0.0.1 Mock，不是 LIVE 厂商验证',()=>{
  it('PARAM-DIALECT-01 按受控方言转换思考参数且保留合法零值',()=>{
    expect(serializeChatParameters({thinking_mode:'enabled',temperature:0},'deepseek')).toMatchObject({thinking:{type:'enabled'},temperature:0});
    expect(serializeChatParameters({thinking_mode:'disabled'},'qwen')).toMatchObject({enable_thinking:false});
    expect(serializeChatParameters({thinking_mode:'disabled'},'kimi')).toMatchObject({thinking:{type:'disabled'}});
    expect(()=>serializeChatParameters({thinking_mode:'enabled'},'standard')).toThrow('没有实现思考模式参数转换');
  });
  it('MODEL-URL-01 旧配置沿用默认路径，完整 URL 不重复拼接',()=>{
    expect(resolveEndpoint({protocol:'openai',baseUrl:'https://api.example.com/v1'},{},'chat').requestUrl).toBe('https://api.example.com/v1/chat/completions');
    expect(resolveEndpoint({protocol:'gemini',baseUrl:'https://generativelanguage.googleapis.com/v1beta'},{model:'gemini-test'},'chat').requestUrl).toBe('https://generativelanguage.googleapis.com/v1beta/models/gemini-test:streamGenerateContent?alt=sse');
    expect(resolveEndpoint({protocol:'openai',baseUrl:'https://api.example.com/v1'},{endpointConfig:{chat:{adapter:'openai',addressMode:'model-base',baseUrlOverride:'https://model.example.com/custom',timeoutMs:90000}}},'chat').requestUrl).toBe('https://model.example.com/custom/chat/completions');
    expect(resolveEndpoint({protocol:'openai',baseUrl:'https://api.example.com/v1'},{endpointConfig:{chat:{adapter:'openai',addressMode:'full-url',requestUrl:'https://model.example.com/exact/invoke',timeoutMs:90000}}},'chat').requestUrl).toBe('https://model.example.com/exact/invoke');
  });
  it('MODEL-URL-02 百炼图像与视频原生请求体、鉴权任务路径契约',async()=>{
    const image=snapshot({operation:'image-edit',attachments:['image'],endpoint:{adapter:'dashscope-image',addressMode:'full-url',requestUrl:'https://dashscope.aliyuncs.com/api/v1/services/aigc/image-generation/generation',statusUrlTemplate:'https://dashscope.aliyuncs.com/api/v1/tasks/{taskId}',timeoutMs:120000}});
    const imageBody=await buildDashScopeBody(image,{size:'1024x1024'},loadAsset);
    expect(imageBody).toMatchObject({model:'mock-text',input:{messages:[{role:'user',content:[{image:expect.stringMatching(/^data:image\/png;base64,/)},{text:'协议你好'}]}]},parameters:{size:'1024x1024'}});
    const video=snapshot({operation:'video',attachments:['image'],endpoint:{adapter:'dashscope-video',addressMode:'full-url',requestUrl:'https://dashscope.aliyuncs.com/api/v1/services/aigc/video-generation/video-synthesis',statusUrlTemplate:'https://dashscope.aliyuncs.com/api/v1/tasks/{taskId}',timeoutMs:120000}});
    expect(await buildDashScopeBody(video,{seconds:'4'},loadAsset)).toMatchObject({input:{prompt:'协议你好',img_url:expect.stringMatching(/^data:image\/png;base64,/)},parameters:{seconds:'4'}});
  });
  it('IMG-03 百炼异步图像从 choices.message.content.image 提取终态资产',async()=>{
    const ctx=context({operation:'image',model:'qwen-image-3.0-pro',endpoint:{adapter:'dashscope-image',addressMode:'full-url',requestUrl:`${mock.baseUrl.replace(/\/v1$/,'')}/api/v1/services/aigc/image-generation/generation`,statusUrlTemplate:`${mock.baseUrl.replace(/\/v1$/,'')}/api/v1/tasks/{taskId}`,timeoutMs:120000}});
    const result=await collect(ctx);expect(result.error).toBeUndefined();const submitted=result.events.find(event=>event.type==='submitted');expect(submitted?.type).toBe('submitted');
    const pending=await pollVideo(ctx,(submitted as Extract<ExecutorEvent,{type:'submitted'}>).jobId);expect(pending.status).toBe('running');
    const completed=await pollVideo(ctx,(submitted as Extract<ExecutorEvent,{type:'submitted'}>).jobId);
    expect(completed).toMatchObject({status:'succeeded',assetUrls:[`${mock.baseUrl.replace(/\/v1$/,'')}/assets/image.png`],usage:{output_image_count:1}});
  });
  it.each(['openai','anthropic','gemini','mock'] as const)('CHAT-01 DEBUG-03 USE-01 %s 流式中文、多字节与最终用量',async protocol=>{
    const ctx=context({protocol,parameters:{temperature:0.4,max_tokens:80,top_k:0,system:'回答使用中文'}}),result=await collect(ctx);
    expect(result.error).toBeUndefined();expect(result.text).toContain('协议你好，你好🌍。');expect(result.text).not.toContain('�');
    const records=mock.records.filter(r=>r.model==='mock-text');const request=records.at(-1)!;
    if(protocol==='anthropic'){expect(request.path).toBe('/v1/messages');expect(request.headers['x-api-key']).toBe(ctx.secret);expect(request.body.system).toBe('回答使用中文');}
    else if(protocol==='gemini'){expect(request.path).toBe('/v1/models/mock-text:streamGenerateContent');expect(request.headers['x-goog-api-key']).toBe(ctx.secret);expect(request.body.generationConfig).toEqual({temperature:0.4,topK:0,maxOutputTokens:80});}
    else {expect(request.path).toBe('/v1/chat/completions');expect(request.headers.authorization).toBe(`Bearer ${ctx.secret}`);expect(request.body.top_k).toBe(0);expect(request.body.stream_options).toEqual({include_usage:true});}
    const events=result.events.filter(e=>e.type==='usage');expect(events.length).toBeGreaterThan(0);
    expect(normalizeUsage(events.at(-1)!.raw,protocol)).toMatchObject({inputTokens:'1000',outputTokens:protocol==='gemini'?'600':'500',totalTokens:protocol==='gemini'?'1600':'1500',cacheTokens:'200'});
    expect(JSON.stringify(result.events.filter(e=>e.type==='request'))).not.toContain(ctx.secret);
  });
  it('KEY-01 请求使用明确选定的两个同厂商凭据，不隐藏轮换',async()=>{
    for(const secret of ['fixture-key-A','fixture-key-B']){const result=await collect({...context(),secret});expect(result.error).toBeUndefined();expect(mock.records.at(-1)!.headers.authorization).toBe(`Bearer ${secret}`);}
  });
  it('MODEL-01 MODEL-03 两个配置参数和历史快照保持各自版本',async()=>{
    const first=context({parameters:{temperature:0.1},deploymentVersion:1}),second=context({parameters:{temperature:1.1},deploymentVersion:2});
    await collect(first);await collect(second);expect(mock.records.at(-2)!.body.temperature).toBe(0.1);expect(mock.records.at(-1)!.body.temperature).toBe(1.1);expect(first.snapshot.deploymentVersion).toBe(1);
  });
  it.each(['openai','anthropic','gemini'] as const)('PLAY-02 CHAT-01 %s 视觉附件正确编码',async protocol=>{
    const result=await collect(context({protocol,attachments:['image'],messages:[{role:'user',content:'识别图片',attachments:['image']}]}));expect(result.error).toBeUndefined();
    const body=JSON.stringify(mock.records.at(-1)!.body);expect(body).toContain(png.toString('base64'));expect(body).toContain('image/png');
  });
  it('MODEL-02 能力和不支持参数在发起HTTP之前拒绝',()=>{
    const base=snapshot();expect(()=>validateCapabilities({...base,attachments:['image'],capabilities:{...base.capabilities,vision:false}})).toThrow('视觉');
    expect(()=>validateCapabilities({...base,parameters:{temperature:0.5},capabilities:{...base.capabilities,parameters:[]}})).toThrow('temperature');
    expect(()=>validateCapabilities({...base,protocol:'anthropic',operation:'image'})).toThrow('协议');
    expect(()=>validateCapabilities({...base,operation:'asr'})).toThrow('上传');
  });
  it('CHAT-02 断流保留已收文本并明确失败',async()=>{const result=await collect(context({model:'mock-disconnect'}));expect(result.text.length).toBeGreaterThan(0);expect(result.error).toMatchObject({code:'STREAM_INTERRUPTED'});});
  it('CHAT-02 慢首字可取消，上游等待超时不假称成功',async()=>{
    const result=await collect(context({model:'mock-slow'},AbortSignal.timeout(70)));expect(result.error).toBeDefined();expect(result.text).toBe('');
    const timeout=await collect(context({model:'mock-timeout'},AbortSignal.timeout(70)));expect(timeout.error).toBeDefined();
  });
  it('CHAT-03 CHAT-05 HTTP 时间证据确认双请求重叠，一侧失败不影响另一侧',async()=>{
    const offset=mock.records.length;const [a,b]=await Promise.all([collect(context({model:'mock-fail'})),collect(context({model:'mock-slow'}))]);
    expect(a.error).toMatchObject({code:'PROVIDER_500'});expect(b.error).toBeUndefined();expect(b.text).toContain('本地 Mock');
    const records=mock.records.slice(offset);expect(records).toHaveLength(2);expect(Math.abs(records[0].startedAt-records[1].startedAt)).toBeLessThan(300);expect(records[1].startedAt).toBeLessThan(records[1].finishedAt!);
    const both=mock.records.length;const [c,d]=await Promise.all([collect(context({model:'mock-slow'})),collect(context({model:'mock-text'}))]);expect(c.error).toBeUndefined();expect(d.error).toBeUndefined();const overlap=mock.records.slice(both);expect(Math.max(...overlap.map(r=>r.startedAt))).toBeLessThan(Math.min(...overlap.map(r=>r.finishedAt!)));
  });
  it('CHAT-07 独立上下文按调用快照传递，不串入另一分支',async()=>{
    for(const side of ['A','B'])await collect(context({messages:[{role:'user',content:'第一轮'},{role:'assistant',content:`只有${side}回复`},{role:'user',content:'第二轮'}]}));
    expect(JSON.stringify(mock.records.at(-2)!.body.messages)).toContain('只有A回复');expect(JSON.stringify(mock.records.at(-2)!.body.messages)).not.toContain('只有B回复');expect(JSON.stringify(mock.records.at(-1)!.body.messages)).toContain('只有B回复');
  });
  it.each(['401','429','503'])('KEY-04 JOB-05 USE-04 HTTP %s 失败仍保留厂商返回用量',async status=>{
    const result=await collect(context({model:`mock-${status}`}));expect(result.error).toMatchObject({code:`PROVIDER_${status}`});expect(result.events.filter(e=>e.type==='usage')).toEqual([expect.objectContaining({raw:{prompt_tokens:3,completion_tokens:0,total_tokens:3}})]);
  });
  it('DEBUG-04 USE-04 缺失 usage 不生成虚假零事件',async()=>{const result=await collect(context({model:'mock-missing-usage'}));expect(result.error).toBeUndefined();expect(result.events.filter(e=>e.type==='usage')).toEqual([]);});
  it('CHAT-02 USE-04 流中错误仍保留同事件厂商usage与部分正文',async()=>{const result=await collect(context({model:'mock-stream-error'}));expect(result.text.length).toBeGreaterThan(0);expect(result.error).toMatchObject({code:'PROVIDER_STREAM_ERROR'});expect(result.events.filter(e=>e.type==='usage').at(-1)!.raw).toMatchObject({total_tokens:9});});
  it('USE-01 超安全整数原始HTTP JSON解析保持精度',async()=>{const result=await collect(context({model:'mock-bigint'}));expect(result.error).toBeUndefined();const last=result.events.filter(e=>e.type==='usage').at(-1)!;expect(normalizeUsage(last.raw,'mock').totalTokens).toBe('9007199254740995');});
  it('USE-02 重放与更正事件保留事件ID和递增revision，供持久层去重',async()=>{const result=await collect(context({model:'mock-correction'}));expect(result.error).toBeUndefined();const events=result.events.filter(e=>e.type==='usage');expect(events.map(e=>e.eventId)).toEqual(['usage-final','usage-final','usage-correction']);expect(events.at(-1)!.raw).toMatchObject({total_tokens:1600});});
  it.each(['openai','anthropic','gemini'] as const)('SEC-04 %s tool_call仅返回数据而不执行工具',async protocol=>{const offset=mock.records.length,result=await collect(context({protocol,model:'mock-tools'}));expect(result.error).toBeUndefined();expect(result.events.find(e=>e.type==='result')).toMatchObject({data:{execution:'未执行工具，仅展示厂商返回参数'}});expect(mock.records.length-offset).toBe(1);});
  it('IMG-01 图像生成与编辑真实multipart，有效图像与张数独立记录',async()=>{
    for(const operation of ['image','image-edit'] as const){const result=await collect(context({protocol:'openai',operation,attachments:operation==='image-edit'?['image']:[],parameters:{n:2,size:'1024x1024'}}));expect(result.error).toBeUndefined();expect(result.assets).toHaveLength(2);for(const asset of result.assets){expect(await fileTypeFromBuffer(asset.bytes!)).toMatchObject({mime:'image/png'});expect((await sharp(asset.bytes).metadata()).width).toBe(2);expect(await sharp(asset.bytes).raw().toBuffer()).toEqual(Buffer.alloc(12,80));}const units=result.events.filter(e=>e.type==='usage').at(-1)!;expect(normalizeUsage(units.raw,'openai')).toMatchObject({images:'2',totalTokens:null});expect(units.originalRaw).toBeNull();expect(units.unitSources).toEqual({images:'response.data.length'});}
    expect(mock.records.at(-1)!.headers['content-type']).toContain('multipart/form-data');expect(mock.records.at(-1)!.body['image[]']).toMatchObject({name:'测试图片.png',type:'image/png',size:png.length});
  });
  it.each(['empty','corrupt','corrupt-header'])('IMG-02 异常图像 %s 不得保存为成功',async model=>expect((await collect(context({operation:'image',model:`mock-${model}`}))).error).toBeDefined());
  it('AUD-01 TTS逐流消费得到有效WAV，未知Token保持未知',async()=>{const result=await collect(context({protocol:'openai',operation:'tts',parameters:{voice:'alloy',response_format:'wav'}}));expect(result.error).toBeUndefined();expect(result.assets).toHaveLength(1);expect(result.assets[0].stream).toBeDefined();expect(result.assets[0].bytes).toEqual(wav);expect(await fileTypeFromBuffer(result.assets[0].bytes!)).toMatchObject({mime:'audio/wav'});expect(result.events.filter(e=>e.type==='usage')).toHaveLength(0);});
  it('AUD-02 ASR multipart绑定文件与语言且保留厂商120秒计量',async()=>{const result=await collect(context({protocol:'openai',operation:'asr',attachments:['audio'],parameters:{language:'zh'}}));expect(result.error).toBeUndefined();expect(result.text).toContain('本地 Mock 转写');expect(mock.records.at(-1)!.body.file).toMatchObject({name:'测试音频.wav',size:wav.length,type:'audio/wav'});expect(mock.records.at(-1)!.body.language).toBe('zh');expect(normalizeUsage(result.events.filter(e=>e.type==='usage')[0].raw,'openai')).toMatchObject({audioSeconds:'120',totalTokens:null});});
  it('VID-01 提交查单完成并下载有效MP4（Worker恢复另由integration验证）',async()=>{
    const ctx=context({operation:'video',model:'mock-video',parameters:{seconds:'4'}}),result=await collect(ctx);expect(result.error).toBeUndefined();const submitted=result.events.find(e=>e.type==='submitted')!;expect(submitted.jobId).toMatch(/^mock-video-/);
    expect((await pollVideo(ctx,submitted.jobId)).status).toBe('in_progress');const done=await pollVideo(ctx,submitted.jobId);expect(done.status).toBe('completed');expect(done.seconds).toBe('4');
    const fetched=await safeFetch(`${ctx.snapshot.baseUrl}/videos/${submitted.jobId}/content`,{},true);try{expect(await fileTypeFromBuffer(await limitedBody(fetched.response))).toMatchObject({mime:'video/mp4'});}finally{await fetched.close();}expect(await fileTypeFromBuffer(mp4)).toMatchObject({mime:'video/mp4'});
  });
  it('VID-02 提交响应丢失仍保留上游任务，适配器不自动重复提交',async()=>{const offset=mock.records.length,jobs=mock.jobs.size;const result=await collect(context({operation:'video',model:'mock-video-unknown'}));expect(result.error).toBeDefined();expect(mock.jobs.size).toBe(jobs+1);expect(mock.records.length-offset).toBe(1);expect(result.events.some(e=>e.type==='submitted')).toBe(false);});
  it('VEC-01 Embedding乱序索引重排与维度、相似度匹配输入',async()=>{const result=await collect(context({protocol:'openai',operation:'embedding',documents:['甲','乙'],parameters:{dimensions:3}}));expect(result.error).toBeUndefined();expect(result.events.find(e=>e.type==='result')).toMatchObject({data:{dimensions:3,inputs:['甲','乙'],vectors:[[0.1,0.2,0.3],[0.2,0.3,0.4]]}});const bad=await collect(context({operation:'embedding',model:'mock-invalid-vector',documents:['甲']}));expect(bad.error).toBeDefined();});
  it('VEC-02 Cohere Rerank排序映射原文ID，非Token单位不假装Token',async()=>{const result=await collect(context({protocol:'cohere',operation:'rerank',documents:['甲','乙','丙'],parameters:{top_n:2}}));expect(result.error).toBeUndefined();expect(result.events.find(e=>e.type==='result')).toMatchObject({data:[{index:2,document:'丙',score:0.75},{index:1,document:'乙',score:0.5}]});expect(normalizeUsage(result.events.filter(e=>e.type==='usage')[0].raw,'cohere').totalTokens).toBeNull();});
  it('ASSET-02 每个远程重定向重新校验目标，带鉴权请求禁止跟随',async()=>{
    await expect(safeFetch('http://127.0.0.1:4319/assets/redirect-private',{},true)).rejects.toThrow();await expect(safeFetch('http://127.0.0.1:4319/assets/redirect-ok',{headers:{Authorization:'Bearer fixture'}},true)).rejects.toThrow('重定向');
    const response=await safeFetch('http://127.0.0.1:4319/assets/redirect-ok',{},true);try{expect(await limitedBody(response.response)).toEqual(png);}finally{await response.close();}
  });
  it('ASSET-03 过期资产URL保留可诊断HTTP410而非下载成功',async()=>{const result=await collect(context({operation:'image',model:'mock-expired-asset'}));expect(result.assets[0].url).toContain('expired');const response=await safeFetch(result.assets[0].url!,{},true);try{expect(response.response.status).toBe(410);await limitedBody(response.response);}finally{await response.close();}});
});
