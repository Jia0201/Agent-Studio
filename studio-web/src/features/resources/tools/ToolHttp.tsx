import {useRef} from 'react';
import {Paperclip, X} from 'lucide-react';
import {checkSessionSelection, sessionFileAccept} from '@agent-studio/contracts/legacy/agent/sandbox';
import {Button, Input, Select} from '@/shared/ui';
import {objectJson, pretty, type Config} from './toolsApi';
import {pathFields} from './ToolParams';

const methods=['GET','POST','PUT','DELETE'];
const formats=['application/json','multipart/form-data','application/x-www-form-urlencoded'];
const fieldPattern=/^[A-Za-z_][A-Za-z0-9_-]{0,63}$/;
const queryHint='查询参数仅支持字符串、数字和布尔值。';
const formHint='表单字段仅支持字符串、数字、布尔值及其一维数组。数组按同名字段重复发送。';
const multipart=(config:Config)=>config.method==='POST' && config.contentType==='multipart/form-data';
const query=(config:Config)=>config.method==='GET' || config.method==='DELETE';

export function fileFieldError(config:Config,schema:string) {
  const paths=pathFields(config.url);
  if (config.url?.replace(/\/\{[A-Za-z_][A-Za-z0-9_-]{0,63}\}(?=\/|$)/g,'/_').match(/[{}]/))
    return '路径参数须单独占一段，例如 /orders/{id}。';
  if (config.fileField && paths.includes(config.fileField)) return '文件字段名不能与路径参数重名。';
  if (paths.length) {
    const props=objectJson(schema).properties as Record<string,{type?:string}>|undefined;
    if (paths.some(key=>props && Object.hasOwn(props,key) && !['string','number','integer','boolean'].includes(props[key]?.type ?? '')))
      return '路径参数仅支持字符串、数字或布尔值。';
  }
  if (!multipart(config) || !config.fileField) return '';
  if (!fieldPattern.test(config.fileField)) return '文件字段名以字母或下划线开头，可含字母、数字、下划线或连字符，最多 64 个字符。';
  try {
    const properties=objectJson(schema).properties;
    if (properties && Object.hasOwn(properties,config.fileField)) return '文件字段名不能与入参定义中的字段重名。';
  } catch { /* The schema editor reports invalid JSON. */ }
  return '';
}

export function httpRequest(config:Config,input:Record<string,unknown>,files:File[]) {
  const isQuery=query(config);
  const format=config.contentType ?? 'application/json';
  if (multipart(config) && config.fileField && Object.hasOwn(input,config.fileField))
    return {error:'请通过文件选择器上传文件，测试入参中不要填写文件字段。'};
  const paths=pathFields(config.url);
  let address=config.url || 'https://api.example.com/orders';
  for (const name of paths) {
    const value=Object.hasOwn(input,name)?input[name]:undefined;
    if (!['string','number','boolean'].includes(typeof value) || !String(value).trim())
      return {error:'请填写路径参数 '+name};
    if (/[/\\%\u0000-\u001f\u007f-\u009f]/.test(String(value)) || /^\.{1,2}$/.test(String(value).trim()))
      return {error:'路径参数 '+name+' 不能包含斜杠、百分号、控制字符或相对路径。'};
    const encoded=encodeURIComponent(String(value)).replace(/[!'()*]/g,ch=>'%'+ch.charCodeAt(0).toString(16).toUpperCase());
    address=address.replaceAll('{'+name+'}',encoded);
  }
  const fieldsToSend=Object.entries(input).filter(([key])=>!paths.includes(key));
  if (!isQuery && format==='application/json')
    return {address,preview:'\nContent-Type: application/json\n\n'+pretty(Object.fromEntries(fieldsToSend))};
  const params=new URLSearchParams();
  for (const [name,field] of fieldsToSend) {
    if (!isQuery && !fieldPattern.test(name)) return {error:'请检查表单字段名，使用入参定义中的字段名。'};
    const values=!isQuery && Array.isArray(field) ? field : [field];
    for (const value of values) {
      if (typeof value!=='string' && typeof value!=='boolean' && !Number.isFinite(value))
        return {error:isQuery ? queryHint : formHint};
      params.append(name,String(value));
    }
  }
  if (isQuery) return {address,preview:params.size ? '?'+params.toString().replaceAll('+','%20') : ''};
  const prefix='\nContent-Type: '+format+'\n\n';
  if (!multipart(config)) return {address,preview:prefix+params.toString()};
  const fields=Array.from(params,([name,value])=>name+' = '+JSON.stringify(value));
  for (const file of files) fields.push(config.fileField+' = '+file.name+'（文件）');
  return {address,preview:prefix+fields.join('\n')};
}

type Props={config:Config;args:string;schema:string;files:File[];locked:boolean;change:(patch:Partial<Config>)=>void};
export function ToolHttp({config,args,schema,files,locked,change}:Props) {
  const method=config.method;
  const format=config.contentType ?? 'application/json';
  let fieldError='';
  let request:{address?:string;preview?:string;error?:string};
  try { fieldError=fileFieldError(config,schema); } catch {fieldError='请检查入参定义。';}
  try { request=httpRequest(config,objectJson(args),files); }
  catch { request={error:'请检查试运行参数。'}; }
  return <div className="tt-http">
    <label htmlFor="tt-http-address">请求地址</label>
    <div className="tt-http-url">
      <Select value={method} disabled={locked} aria-label="HTTP 方法"
        onValueChange={value=>change({method:value as Config['method']})}>
        {methods.map(item=><option key={item} value={item}>{item}</option>)}
      </Select>
      <Input id="tt-http-address" aria-label="请求地址" placeholder="https://api.example.com/orders/{id}" value={config.url ?? ''}
        disabled={locked} onChange={e=>change({url:e.target.value.trim()})}/>
    </div>
    {method==='POST' && <div className="tt-http-form">
      <div className="tt-format"><span>请求体格式</span>
      <Select value={format} disabled={locked} aria-label="请求体格式" className="tt-http-format"
        onValueChange={value=>change({contentType:value as Config['contentType']})}>
        {formats.map(item=><option key={item} value={item}>{item}</option>)}
      </Select>
      </div>
      {multipart(config) && <div className="tt-format">
        <label htmlFor="tt-file-field">文件字段名</label>
        <Input id="tt-file-field" className="tt-http-format" value={config.fileField ?? ''} disabled={locked}
          placeholder="可选，例如 file" aria-invalid={!!fieldError} aria-describedby={fieldError?'tt-file-field-help':undefined}
          onChange={e=>change({fileField:e.target.value.trim()})}/>
        {fieldError && <p id="tt-file-field-help" className="tt-error">{fieldError}</p>}
      </div>}
    </div>}
    <div className="tt-preview">
      <div className="tt-heading"><strong>请求预览</strong>
        <small>{query(config)?'Query':format==='application/json'?'JSON':multipart(config)?'Form Data':'URL Encoded'}</small>
      </div>
      <pre><b>{method}</b> {request.address || config.url}{request.preview ??
        <span className="tt-error">{'\n'+request.error}</span>}</pre>
    </div>
  </div>;
}

type PickerProps={files:File[];locked:boolean;replace:(files:File[])=>void;onError:(message:string)=>void};
export function ToolFilePicker({files,locked,replace,onError}:PickerProps) {
  const input=useRef<HTMLInputElement>(null);
  function add(batch:File[]) {
    if (!batch.length || locked) return;
    const next=[...files,...batch];
    try {checkSessionSelection(next,true);replace(next);}
    catch (cause) {onError((cause as Error).message);}
  }
  return <section className="tt-upload" aria-label="试运行文件">
    <div className="tt-heading"><strong>上传文件</strong>
      <input type="file" multiple hidden ref={input} accept={sessionFileAccept(true)} disabled={locked}
        aria-label="选择试运行文件" onChange={e=>{add(Array.from(e.target.files ?? []));e.target.value='';}}/>
      <Button size="sm" variant="ghost" disabled={locked || files.length>=8} onClick={()=>input.current?.click()}>
        <Paperclip/>选择文件</Button>
    </div>
    <p className="tt-help">最多 8 个，单个 ≤ 1 MiB，合计 ≤ 2 MiB</p>
    {files.map((file,i)=><div className="tt-upload-row" key={file.name}>
      <bdi title={file.name}>{file.name}</bdi><small>{file.size<1024?file.size+' B':Math.ceil(file.size/1024)+' KiB'}</small>
      <Button variant="ghost" size="icon" disabled={locked} aria-label={'移除文件 '+file.name}
        onClick={()=>replace(files.filter((_,index)=>index!==i))}><X/></Button>
    </div>)}
  </section>;
}
