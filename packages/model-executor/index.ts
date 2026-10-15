import JSONbig from 'json-bigint';
import { Blob } from 'node:buffer';
import { Readable } from 'node:stream';
import { FormData } from 'undici';
import { fileTypeFromBuffer } from 'file-type';
import sharp from 'sharp';
import type { Json, Snapshot, Parameters, Adapter, Operation, EndpointOperation } from '../contracts/index';
import { AppError, redact } from '../domain/security';
import { safeFetch, limitedBody } from './network';
import { parseSSE } from './sse';
import { responsesParameters } from './responses';

const json=JSONbig({storeAsString:true,protoAction:'error',constructorAction:'error'});
type Obj={ [key:string]: unknown };
const obj=(v:unknown)=>(v&&typeof v==='object'?v:{}) as Obj;
const list=(v:unknown)=>Array.isArray(v)?v:[];
const retryAfter=(value:string|null)=>{if(!value)return undefined;const seconds=Number(value),raw=Number.isFinite(seconds)?seconds*1000:Date.parse(value)-Date.now();return Number.isFinite(raw)?Math.min(30_000,Math.max(250,raw)):undefined;};
export type ExecutorEvent = {type:'request';data:Json}|{type:'delta';text:string}|{type:'usage';raw:Json;originalRaw?:Json;unitSources?:Record<string,string>;eventId:string;revision:number}|{type:'result';data:Json}|{type:'asset';bytes?:Buffer;stream?:Readable;url?:string;mime:string;name:string}|{type:'submitted';jobId:string}|{type:'request-id';requestId:string};
export interface AssetInput {bytes:Buffer;mime:string;name:string}
export interface ExecutionContext {snapshot:Snapshot;secret:string;signal:AbortSignal;mockEnabled:boolean;loadAsset:(id:string)=>Promise<AssetInput>}
export const protocolOperations={openai:['chat','image','image-edit','tts','asr','video','embedding'],anthropic:['chat'],gemini:['chat'],cohere:['rerank'],mock:['chat','image','image-edit','tts','asr','video','embedding','rerank']};
export const adapterOperations:Record<Adapter,Operation[]>={...protocolOperations,'openai-responses':['chat'],'dashscope-image':['image','image-edit'],'dashscope-video':['video']} as Record<Adapter,Operation[]>;
const defaultPaths:Record<Adapter,Partial<Record<Operation,string>>>={'openai-responses':{chat:'/responses'},openai:{chat:'/chat/completions',image:'/images/generations','image-edit':'/images/edits',tts:'/audio/speech',asr:'/audio/transcriptions',video:'/videos',embedding:'/embeddings'},anthropic:{chat:'/messages'},gemini:{},cohere:{rerank:'/rerank'},mock:{chat:'/chat/completions',image:'/images/generations','image-edit':'/images/edits',tts:'/audio/speech',asr:'/audio/transcriptions',video:'/videos',embedding:'/embeddings',rerank:'/rerank'},'dashscope-image':{image:'/api/v1/services/aigc/image-generation/generation','image-edit':'/api/v1/services/aigc/image-generation/generation'},'dashscope-video':{video:'/api/v1/services/aigc/video-generation/video-synthesis'}};
export function resolveEndpoint(provider:{protocol:string;baseUrl:string},config:{model?:string;endpointConfig?:Partial<Record<Operation,EndpointOperation>>},operation:Operation){const configured=config.endpointConfig?.[operation],adapter=(configured?.adapter??provider.protocol) as Adapter,path=adapter==='gemini'&&operation==='chat'&&config.model?`/models/${encodeURIComponent(config.model)}:streamGenerateContent?alt=sse`:defaultPaths[adapter]?.[operation];if(!path&&!(configured?.addressMode==='full-url'&&configured.requestUrl))throw new AppError(400,'协议适配器未实现当前操作');const mode=configured?.addressMode??'inherit',base=(mode==='model-base'?configured?.baseUrlOverride:provider.baseUrl)?.replace(/\/$/,'');const requestUrl=mode==='full-url'?configured!.requestUrl!:base!+path;return {adapter,addressMode:mode,timeoutMs:configured?.timeoutMs??120000,...(configured?.baseUrlOverride?{baseUrlOverride:configured.baseUrlOverride}:{}),requestUrl,...(configured?.statusUrlTemplate?{statusUrlTemplate:configured.statusUrlTemplate}:adapter.startsWith('dashscope-')?{statusUrlTemplate:provider.baseUrl.replace(/\/$/,'')+'/api/v1/tasks/{taskId}'}:{}),...(configured?.cancelUrlTemplate?{cancelUrlTemplate:configured.cancelUrlTemplate}:{})};}
export function validateCapabilities(s:Snapshot){
  const adapter=s.endpoint?.adapter??s.protocol;if(!s.capabilities.operations.includes(s.operation)||!adapterOperations[adapter].includes(s.operation))throw new AppError(400,'当前协议或模型不支持此操作');
  if(s.attachments.length&&s.operation==='chat'&&!s.capabilities.vision)throw new AppError(400,'该模型不支持视觉附件');
  for(const key of Object.keys(s.parameters))if(key!=='system'&&!s.capabilities.parameters.includes(key as keyof Parameters))throw new AppError(400,`该配置不支持参数 ${key}`);
  if(s.operation==='rerank'&&(!s.documents?.length||(s.parameters.top_n??1)>s.documents.length))throw new AppError(400,'重排文档或返回数量无效');
  if(['asr','image-edit'].includes(s.operation)&&!s.attachments.length)throw new AppError(400,'请先上传必要的输入文件');
}
async function content(s:Snapshot,load:ExecutionContext['loadAsset'],format:'openai'|'anthropic'|'gemini'){
  return Promise.all(s.messages.map(async m=>{
    const files=await Promise.all((m.attachments??[]).map(load));if(files.some(f=>!f.mime.startsWith('image/')))throw new AppError(400,'视觉对话仅支持图片附件');
    if(format==='openai')return {role:m.role,content:files.length?[{type:'text',text:m.content},...files.map(f=>({type:'image_url',image_url:{url:`data:${f.mime};base64,${f.bytes.toString('base64')}`}}))]:m.content};
    if(format==='anthropic')return {role:m.role,content:[{type:'text',text:m.content},...files.map(f=>({type:'image',source:{type:'base64',media_type:f.mime,data:f.bytes.toString('base64')}}))]};
    return {role:m.role==='assistant'?'model':'user',parts:[{text:m.content},...files.map(f=>({inline_data:{mime_type:f.mime,data:f.bytes.toString('base64')}}))]};
  }));
}
export async function buildDashScopeBody(s:Snapshot,parameters:Parameters,load:ExecutionContext['loadAsset']){
  if(s.endpoint?.adapter==='dashscope-image'){
    const images=await Promise.all(s.attachments.map(async id=>{const file=await load(id);if(!file.mime.startsWith('image/'))throw new AppError(400,'百炼图像接口只接受图片参考素材');return {image:`data:${file.mime};base64,${file.bytes.toString('base64')}`};}));
    return {model:s.model,input:{messages:[{role:'user',content:[...images,{text:s.input}]}]},parameters};
  }
  if(s.endpoint?.adapter==='dashscope-video'){
    const reference=s.attachments[0]?await load(s.attachments[0]):undefined;if(reference&&!reference.mime.startsWith('image/'))throw new AppError(400,'百炼视频参考素材必须是图片');
    return {model:s.model,input:{prompt:s.input,...(reference?{img_url:`data:${reference.mime};base64,${reference.bytes.toString('base64')}`}:{})},parameters};
  }
  throw new AppError(400,'当前快照不是百炼原生接口');
}
export function serializeChatParameters(parameters:Parameters,dialect:NonNullable<EndpointOperation['parameterDialect']>='standard'){
  const output={...parameters} as Parameters&Obj;delete output.system;
  const thinking=output.thinking_mode;delete output.thinking_mode;
  if(thinking!==undefined){
    if(dialect==='qwen')output.enable_thinking=thinking==='enabled';
    else if(dialect==='deepseek'||dialect==='mimo'||dialect==='kimi')output.thinking={type:thinking};
    else throw new AppError(400,'当前协议没有实现思考模式参数转换','PARAMETER_UNSUPPORTED');
  }
  if(output.reasoning_effort!==undefined&&!['deepseek','kimi','gemini','standard'].includes(dialect))throw new AppError(400,'当前协议没有实现思考强度参数转换','PARAMETER_UNSUPPORTED');
  return output;
}
export async function* execute(ctx:ExecutionContext):AsyncGenerator<ExecutorEvent>{
  const s=ctx.snapshot;validateCapabilities(s);const adapter=s.endpoint?.adapter??s.protocol,mock=adapter==='mock';if(mock&&!ctx.mockEnabled)throw new AppError(403,'Mock 厂商未启用');
  const base=s.baseUrl.replace(/\/$/,''),p=serializeChatParameters(s.parameters,s.endpoint?.parameterDialect);let path='',body:Obj|FormData,headers:Record<string,string>={Authorization:`Bearer ${ctx.secret}`};
  if(s.operation==='chat'){
    if(adapter==='openai-responses'){
      path='/responses';
      const input=await Promise.all(s.messages.map(async message=>({role:message.role,content:[{type:message.role==='assistant'?'output_text':'input_text',text:message.content},...await Promise.all((message.attachments??[]).map(async id=>{const file=await ctx.loadAsset(id);if(!file.mime.startsWith('image/'))throw new AppError(400,'视觉对话仅支持图片附件');return {type:'input_image',image_url:`data:${file.mime};base64,${file.bytes.toString('base64')}`};}))]})));
      body={model:s.model,...responsesParameters(p),input,stream:true,store:false,...(s.parameters.system?{instructions:s.parameters.system}:{})};
    }else if(adapter==='anthropic'){
      path='/messages';headers={'x-api-key':ctx.secret,'anthropic-version':'2023-06-01'};
      body={model:s.model,max_tokens:p.max_tokens??2048,...p,stream:true,messages:await content(s,ctx.loadAsset,'anthropic'),...(s.parameters.system?{system:s.parameters.system}:{})};
      if(p.tools)body.tools=p.tools.map(t=>({name:t.function.name,description:t.function.description,input_schema:t.function.parameters}));
    }else if(adapter==='gemini'){
      path=`/models/${encodeURIComponent(s.model)}:streamGenerateContent?alt=sse`;headers={'x-goog-api-key':ctx.secret};
      body={contents:await content(s,ctx.loadAsset,'gemini'),generationConfig:{temperature:p.temperature,topP:p.top_p,topK:p.top_k,maxOutputTokens:p.max_tokens},...(s.parameters.system?{systemInstruction:{parts:[{text:s.parameters.system}]}}:{}),...(p.tools?{tools:[{functionDeclarations:p.tools.map(t=>t.function)}]}:{})};
    }else{path='/chat/completions';body={model:s.model,...p,stream:true,stream_options:{include_usage:true},messages:[...(s.parameters.system?[{role:'system',content:s.parameters.system}]:[]),...await content(s,ctx.loadAsset,'openai')]};}
  }else if(adapter==='dashscope-image'||adapter==='dashscope-video'){headers={Authorization:`Bearer ${ctx.secret}`,'X-DashScope-Async':'enable'};body=await buildDashScopeBody(s,p,ctx.loadAsset);}
  else if(s.operation==='image'){path='/images/generations';body={model:s.model,prompt:s.input,...p};}
  else if(s.operation==='embedding'){path='/embeddings';body={model:s.model,input:s.documents??s.input.split('\n').filter(Boolean),...p};}
  else if(s.operation==='rerank'){path='/rerank';body={model:s.model,query:s.input,documents:s.documents,...p};}
  else if(s.operation==='tts'){path='/audio/speech';body={model:s.model,input:s.input,voice:p.voice??'alloy',...p};}
  else{
    const f=new FormData();f.set('model',s.model);for(const [k,v] of Object.entries(p))f.set(k,String(v));
    if(s.operation==='video'){path='/videos';f.set('prompt',s.input);}else if(s.operation==='image-edit'){path='/images/edits';f.set('prompt',s.input);}else path='/audio/transcriptions';
    for(const id of s.attachments){const file=await ctx.loadAsset(id);f.append(s.operation==='asr'?'file':s.operation==='video'?'input_reference':'image[]',new Blob([new Uint8Array(file.bytes)],{type:file.mime}),file.name);}
    body=f;
  }
  const debugBody=body instanceof FormData?Object.fromEntries([...body.entries()].map(([k,v])=>[k,typeof v==='string'?v:{name:v.name,type:v.type,size:v.size}])):body;
  const requestUrl=s.endpoint?.requestUrl??base+path;
  yield {type:'request',data:redact({method:'POST',url:requestUrl,adapter,headers,body:debugBody},[ctx.secret])};
  // 本地契约测试也验证真实协议形状；网络层仍严格限定唯一 Mock 地址和端口。
  const {response,close}=await safeFetch(requestUrl,{method:'POST',headers:{...headers,...(body instanceof FormData?{}:{'Content-Type':'application/json'})},body:body instanceof FormData?body:JSON.stringify(body),signal:ctx.signal},ctx.mockEnabled);
  let assetStream:Readable|undefined;
  try{
    const requestId=response.headers.get('x-request-id')??response.headers.get('request-id');if(requestId)yield {type:'request-id',requestId};
    if(!response.ok){const raw=await limitedBody(response,64*1024);let usage:Json=null;try{usage=json.parse(raw.toString()).usage??null;}catch{/* 上游错误不一定是 JSON。 */}if(usage)yield {type:'usage',raw:usage,eventId:'error-usage',revision:1};throw new AppError(502,`厂商返回 HTTP ${response.status}`,`PROVIDER_${response.status}`,response.status===429?retryAfter(response.headers.get('retry-after')):undefined);}
    if(s.operation==='chat'){
      if(!response.body)throw new AppError(502,'厂商没有返回流');let revision=0,finished=false,usage:Obj={};const toolCalls:unknown[]=[];
      for await(const e of parseSSE(response.body)){
        if(e.data==='[DONE]'){finished=true;continue;}const r=obj(json.parse(e.data));if(r.error||r.type==='error'){const errorUsage=r.usage??r.usageMetadata;if(errorUsage){revision++;yield {type:'usage',raw:errorUsage as Json,eventId:e.id||`error-usage-${revision}`,revision};}throw new AppError(502,'厂商流返回错误','PROVIDER_STREAM_ERROR');}
        if(adapter==='openai-responses'){
          if(r.type==='response.output_text.delta'&&typeof r.delta==='string')yield {type:'delta',text:r.delta};
          if(r.type==='response.output_item.done'&&obj(r.item).type==='function_call')toolCalls.push(r.item);
          const final=obj(r.response);
          if(final.usage){revision++;yield {type:'usage',raw:final.usage as Json,eventId:e.id||`usage-${revision}`,revision};}
          if(r.type==='response.completed')finished=true;
          if(r.type==='response.failed'||r.type==='response.incomplete')throw new AppError(502,'厂商响应失败或达到限制，已保留部分内容',r.type==='response.incomplete'?'PROVIDER_INCOMPLETE':'PROVIDER_RESPONSE_FAILED');
        }else if(adapter==='anthropic'){
          const delta=obj(r.delta);if(typeof delta.text==='string')yield {type:'delta',text:delta.text};
          if(r.type==='content_block_start'&&obj(r.content_block).type==='tool_use')toolCalls.push(r.content_block);
          if(delta.type==='input_json_delta')toolCalls.push(delta);
          if(obj(r.message).usage||r.usage){usage={...usage,...obj(obj(r.message).usage),...obj(r.usage)};revision++;yield {type:'usage',raw:usage as Json,eventId:e.id||`usage-${revision}`,revision};}
          if(r.type==='message_stop')finished=true;
        }else if(adapter==='gemini'){
          for(const c of list(r.candidates)){for(const part of list(obj(obj(c).content).parts)){if(typeof obj(part).text==='string'&&!obj(part).thought)yield {type:'delta',text:obj(part).text as string};if(obj(part).functionCall)toolCalls.push(obj(part).functionCall);}if(obj(c).finishReason)finished=true;}
          if(r.usageMetadata){revision++;yield {type:'usage',raw:r.usageMetadata as Json,eventId:`usage-${revision}`,revision};}
        }else{
          for(const choice of list(r.choices)){const c=obj(choice),d=obj(c.delta);if(typeof d.content==='string')yield {type:'delta',text:d.content};if(d.tool_calls)toolCalls.push(...list(d.tool_calls));}
          if(r.usage){revision++;yield {type:'usage',raw:r.usage as Json,eventId:e.id||`usage-${revision}`,revision};}
        }
      }
      if(!finished)throw new AppError(502,'厂商流意外中断，已保留部分回复','STREAM_INTERRUPTED');
      if(toolCalls.length)yield {type:'result',data:{toolCalls:toolCalls as Json,execution:'未执行工具，仅展示厂商返回参数'}};
    }else if(s.operation==='tts'){
      if(!response.body)throw new AppError(502,'厂商没有返回音频内容');
      // 消费者在继续迭代前消费流，finally 才关闭上游连接，避免长音频整体入内存。
      const stream=Readable.fromWeb(response.body as unknown as import('node:stream/web').ReadableStream<Uint8Array>);
      assetStream=stream;
      yield {type:'asset',stream,mime:response.headers.get('content-type')?.split(';')[0]??'audio/mpeg',name:`speech.${p.response_format??'mp3'}`};
      if(!stream.readableEnded){stream.destroy();throw new AppError(502,'音频流未完整消费');}
    }else{
      const r=obj(json.parse((await limitedBody(response)).toString()));
      const usage=r.usage??r.usageMetadata??obj(r.meta).billed_units;if(usage)yield {type:'usage',raw:usage as Json,eventId:'final',revision:1};
      if(adapter==='dashscope-image'||adapter==='dashscope-video'){const output=obj(r.output);if(typeof output.task_id!=='string')throw new AppError(502,'上游任务标识缺失','SUBMIT_UNKNOWN');yield {type:'submitted',jobId:output.task_id};yield {type:'result',data:redact(r,[ctx.secret])};}
      else if(s.operation==='video'){if(typeof r.id!=='string')throw new AppError(502,'上游任务标识缺失','SUBMIT_UNKNOWN');yield {type:'submitted',jobId:r.id};yield {type:'result',data:redact(r,[ctx.secret])};}
      else if(s.operation==='image'||s.operation==='image-edit'){
        const data=list(r.data);if(!data.length)throw new AppError(502,'厂商未返回有效图像');
        for(const [i,v]of data.entries()){const a=obj(v);if(typeof a.b64_json==='string'){const bytes=Buffer.from(a.b64_json,'base64'),detected=await fileTypeFromBuffer(bytes);if(!detected||!['image/png','image/jpeg','image/webp'].includes(detected.mime))throw new AppError(502,'厂商图像内容无效');try{await sharp(bytes,{limitInputPixels:40_000_000}).stats();}catch{throw new AppError(502,'厂商图像无法完整解码');}yield {type:'asset',bytes,mime:detected.mime,name:`image-${i+1}.${detected.ext}`};}else if(typeof a.url==='string')yield {type:'asset',url:a.url,mime:'image/png',name:`image-${i+1}.png`};else throw new AppError(502,'图像数据无效');}
        yield {type:'usage',raw:{...obj(usage),images:data.length} as Json,originalRaw:(usage??null) as Json,unitSources:{images:'response.data.length'},eventId:'result-units',revision:2};
      }else if(s.operation==='embedding'){
        const data=list(r.data).map(v=>obj(v)).sort((a,b)=>Number(a.index)-Number(b.index));const expected=s.documents??s.input.split('\n').filter(Boolean);
        if(data.length!==expected.length||data.some((v,i)=>v.index!==i||!Array.isArray(v.embedding)||!v.embedding.length||v.embedding.some((n:unknown)=>typeof n!=='number'||!Number.isFinite(n))))throw new AppError(502,'向量数量、索引或数据无效');
        const vectors=data.map(v=>v.embedding as number[]);if(vectors.some(v=>v.length!==vectors[0].length)||(p.dimensions&&vectors[0].length!==p.dimensions))throw new AppError(502,'向量维度不一致');
        const cosine=(a:number[],b:number[])=>{const norm=Math.hypot(...a)*Math.hypot(...b);return norm?a.reduce((n,v,i)=>n+v*b[i],0)/norm:null;};
        yield {type:'result',data:{vectors,dimensions:vectors[0].length,similarity:vectors.map(a=>vectors.map(b=>cosine(a,b))),inputs:expected}};
      }else if(s.operation==='rerank'){
        const results=list(r.results).map(v=>obj(v));if(!results.length||results.length>(p.top_n??s.documents!.length)||results.some(v=>!Number.isInteger(v.index)||Number(v.index)<0||Number(v.index)>=s.documents!.length||typeof v.relevance_score!=='number'||!Number.isFinite(v.relevance_score))||new Set(results.map(v=>v.index)).size!==results.length)throw new AppError(502,'重排结果格式无效');
        yield {type:'result',data:results.map(v=>({index:v.index,score:v.relevance_score,document:s.documents![Number(v.index)]})) as Json};
      }else{if(typeof r.text!=='string')throw new AppError(502,'厂商未返回转写文本');yield {type:'delta',text:r.text};yield {type:'result',data:redact(r,[ctx.secret])};}
    }
  }finally{if(assetStream&&!assetStream.readableEnded)assetStream.destroy();await close();}
}
export async function pollVideo(ctx:ExecutionContext,jobId:string){
  const adapter=ctx.snapshot.endpoint?.adapter??ctx.snapshot.protocol;
  const url=ctx.snapshot.endpoint?.statusUrlTemplate?.replace('{taskId}',encodeURIComponent(jobId))??ctx.snapshot.baseUrl.replace(/\/$/,'')+'/videos/'+encodeURIComponent(jobId);
  const {response,close}=await safeFetch(url,{headers:{Authorization:`Bearer ${ctx.secret}`},signal:ctx.signal},ctx.mockEnabled);
  try{
    if(!response.ok)throw new AppError(502,`厂商查单返回 HTTP ${response.status}`);
    const raw=obj(json.parse((await limitedBody(response)).toString()));
    if(adapter.startsWith('dashscope-')){
      const output=obj(raw.output),results=output.results,urls:string[]=[];
      if(adapter==='dashscope-image'){
        for(const choice of list(output.choices))for(const item of list(obj(obj(choice).message).content))if(typeof obj(item).image==='string')urls.push(obj(item).image as string);
      }
      if(Array.isArray(results))for(const result of results){const item=obj(result),value=item.url??item.image??item.video_url;if(typeof value==='string')urls.push(value);}
      else{const item=obj(results),value=item.url??item.image??item.video_url;if(typeof value==='string')urls.push(value);}
      if(adapter==='dashscope-video'&&typeof output.video_url==='string')urls.push(output.video_url);
      return {id:jobId,status:String(output.task_status??'UNKNOWN').toLowerCase(),usage:raw.usage as Json,seconds:String(obj(raw.usage).duration??''),assetUrls:[...new Set(urls)],raw};
    }
    return raw as {id:string;status:string;seconds?:string;usage?:Json;error?:unknown};
  }finally{await close();}
}
