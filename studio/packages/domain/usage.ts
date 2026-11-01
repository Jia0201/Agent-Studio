import type { Json, Usage } from '../contracts/index';

export function integer(v:unknown):string|null {if(v===null||v===undefined)return null;if(typeof v==='number'&&(!Number.isSafeInteger(v)||v<0))throw new Error('用量整数超出安全范围或格式错误');if(!['number','string','bigint'].includes(typeof v)||!/^\d+$/.test(String(v)))throw new Error('用量格式错误');return BigInt(String(v)).toString();}
function decimal(value:unknown):string|null {
  if(value==null)return null;
  if(!['number','string'].includes(typeof value)||!/^\d+(?:\.\d+)?$/.test(String(value)))throw new Error('用量时长格式错误');
  const [whole,fraction='']=String(value).split('.');const trailing=fraction.replace(/0+$/,'');return BigInt(whole).toString()+(trailing?'.'+trailing:'');
}
function sumDecimal(values:string[]) {
  const precision=Math.max(...values.map(v=>(v.split('.')[1]??'').length));
  const sum=values.reduce((n,value)=>{const [a,b='']=value.split('.');return n+BigInt(a+b.padEnd(precision,'0'));},0n).toString().padStart(precision+1,'0');
  return decimal(precision?sum.slice(0,-precision)+'.'+sum.slice(-precision):sum)!;
}
export function normalizeUsage(raw:Json,source:string):Usage {
  const r=(raw??{}) as Record<string,unknown>, inDetails=r.prompt_tokens_details as Record<string,unknown>|undefined,outDetails=r.completion_tokens_details as Record<string,unknown>|undefined;
  let input=integer(r.prompt_tokens??r.input_tokens??r.promptTokenCount),output=integer(r.completion_tokens??r.output_tokens??r.candidatesTokenCount);
  const cache=integer(inDetails?.cached_tokens??r.cache_read_input_tokens??r.cachedContentTokenCount);
  // Anthropic 的 cache_read/cache_creation 不包含于 input_tokens，单独并入一次输入总量。
  if(source==='anthropic'&&input!==null) input=(BigInt(input)+BigInt(integer(r.cache_read_input_tokens)??'0')+BigInt(integer(r.cache_creation_input_tokens)??'0')).toString();
  // Gemini thoughts 不含在 candidates 中；并入 output 后 reasoning 只是子集。
  if(source==='gemini'&&output!==null&&r.thoughtsTokenCount!=null)output=(BigInt(output)+BigInt(integer(r.thoughtsTokenCount)!)).toString();
  const reported=integer(r.total_tokens??r.totalTokenCount);
  return {inputTokens:input,outputTokens:output,totalTokens:reported??(input!==null&&output!==null?(BigInt(input)+BigInt(output)).toString():null),cacheTokens:cache,reasoningTokens:integer(outDetails?.reasoning_tokens??r.thoughtsTokenCount),images:integer(r.images),audioSeconds:decimal(r.audio_seconds),videoSeconds:decimal(r.video_seconds),totalSource:reported!==null?'reported':input!==null&&output!==null?'derived':'unknown',source,schemaVersion:1,raw};
}
export function aggregateUsage(rows:(Usage|null)[]){
  const keys=['inputTokens','outputTokens','totalTokens','cacheTokens','reasoningTokens','images'] as const;
  const totals=Object.fromEntries(keys.map(key=>{const known=rows.flatMap(r=>r?.[key]!=null?[r[key]!]:[]);return [key,known.length?known.reduce((s,v)=>s+BigInt(v),0n).toString():null];})) as Pick<Usage,typeof keys[number]|'audioSeconds'|'videoSeconds'>;
  for(const k of ['audioSeconds','videoSeconds'] as const){const known=rows.flatMap(r=>r?.[k]!=null?[r[k]!]:[]);totals[k]=known.length?sumDecimal(known):null;}
  return {...totals,requests:rows.length,unknown:rows.filter(r=>r===null||r.totalTokens===null).length,missingByField:Object.fromEntries(keys.map(k=>[k,rows.filter(r=>r?.[k]==null).length]))};
}
export type UsageRevision={eventId:string;revision:number;usage:Usage};
export function latestUsage(events:UsageRevision[]){return events.reduce<UsageRevision|null>((latest,event)=>!latest||event.revision>latest.revision?event:latest,null)?.usage??null;}
