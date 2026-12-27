import {lazy, Suspense, useEffect, useRef, useState} from 'react';
import {useQueryClient} from '@tanstack/react-query';
import {sessionFileInput, type SessionAttachment} from '@agent-studio/contracts/legacy/agent/sandbox';
import {ArrowLeft, ArrowRight, Braces, Check, Clipboard, Code2, FileUp, Play, Send, SlidersHorizontal, Terminal, X} from 'lucide-react';
import {ApiError} from '@/shared/api/client';
import {clientUuid} from '@/shared/lib/uuid';
import {Button, Dialog, DialogContent, DialogDescription, DialogTitle, Field, Input, Textarea} from '@/shared/ui';
import {useNavigationGuard} from '@/features/studio/useNavigationGuard';
import {ResizableSplit} from '../ResizableSplit';
import {ToolIcon} from './ToolIcon';
import {ToolEnvironment} from './ToolEnvironment';
import {httpRequest, ToolFilePicker, ToolHttp} from './ToolHttp';
import {toolConfigIssue as errorFor} from './toolConfiguration';
import {ToolParams, pathFields} from './ToolParams';
import {ToolFields} from './ToolFields';
import {bytes, failure, kinds, objectJson, pretty, publish, readFile, sample, save, statuses, test,
  type Config, type Detail, type Receipt} from './toolsApi';

const CodeEditor=lazy(()=>import('../CodeEditor').then(module=>({default:module.CodeEditor})));
type Props={seed:Config;existing?:Detail;scope:string[];onCreated:(id:string)=>void;onClose:()=>void;onHref:(href:string)=>void};
type Action='save'|'publish'|'test';
export function ToolEditor({seed,existing,scope,onCreated,onClose,onHref}:Props) {
  const client=useQueryClient();
  const [config,setConfig]=useState(seed);
  const [saved,setSaved]=useState(existing);
  const [schema,setSchema]=useState(pretty(seed.inputSchema));
  const [args,setArgs]=useState(()=>sample(seed.inputSchema));
  const [error,setError]=useState('');
  const [notice,setNotice]=useState('');
  const [result,setResult]=useState<Receipt>();
  const [busy,setBusy]=useState<Action|'upload'>();
  const [confirm,setConfirm]=useState<'publish'|'test'>();
  const [files,setFiles]=useState<File[]>([]);
  const payload=useRef<SessionAttachment[]|undefined>(undefined);
  const [schemaOpen,setSchemaOpen]=useState(false);
  const [rawSchema,setRawSchema]=useState(false);
  const [target,setTarget]=useState('');
  const pending=useRef(false);
  const uncertain=useRef<{action:Action;body:string;key:string}|null>(null);
  const [unknown,setUnknown]=useState(false);
  const active=useRef(true);
  useEffect(()=>{active.current=true;return ()=>{active.current=false;};},[]);
  const upload=useRef<HTMLInputElement>(null);
  const kind=config.kind, http=kind==='http';
  const dirty=pretty(config)!==pretty(saved?.configuration ?? seed) || schema!==pretty((saved?.configuration ?? seed).inputSchema)
    || !saved && !!seed.name;
  const guard=useNavigationGuard(dirty || !!busy || unknown);
  function reset() {setError('');setResult(undefined);setNotice('');}
  function replaceFiles(next:File[]) {
    if (pending.current || unknown) return;
    reset();payload.current=undefined;setFiles(next);
  }
  function change(patch:Partial<Config>) {
    if (pending.current || unknown) return;
    const next={...config,...patch};
    if (next.method!=='POST') delete next.contentType;
    if (next.contentType!=='multipart/form-data' || !next.fileField) delete next.fileField;
    if (next.fileField!==config.fileField) replaceFiles([]);
    reset();setConfig(next);
  }
  function updateDefinition(next:string,before?:string,after?:string) {
    reset();setSchema(next);
    if (!before || before===after) return;
    try {
      const input=objectJson(args);
      if (!Object.hasOwn(input,before)) return;
      const value=input[before];
      delete input[before];
      setArgs(pretty(after?{...input,[after]:value}:input));
    } catch { /* Preserve the current raw draft until it can be parsed. */ }
  }
  function example() {
    try {
      const input=objectJson(sample(objectJson(schema)));
      const paths=pathFields(config.url).filter(name=>!Object.hasOwn(input,name));
      setArgs(pretty({...input,...Object.fromEntries(paths.map(name=>[name,'123']))}));reset();
    } catch {setError('请先修正入参定义。');setSchemaOpen(true);setRawSchema(true);}
  }
  function cache(detail:Detail) {
    client.setQueryData(['custom-tool',...scope,detail.id],detail);
    void client.invalidateQueries({queryKey:['custom-tools',...scope]});
    setSaved(detail);
    setConfig(detail.configuration);
    setSchema(pretty(detail.configuration.inputSchema));
  }
  async function run(action:Action,confirmed=false) {
    if (pending.current) return;
    setConfirm(undefined);setNotice('');setError('');
    const issue=errorFor(config,schema);
    if (issue) {setError(issue);if(issue.startsWith('入参'))setSchemaOpen(true);return;}
    let input:Record<string,unknown>={};
    if(action==='test') {
      setResult(undefined);
      try { input=objectJson(args); }
      catch {setError('请检查试运行参数。');return;}
      if (bytes(args)>16384) {setError('测试入参不能超过 16 KiB。');return;}
      if (http) {
        const preview=httpRequest(config,input,files);
        if (preview.error) {setError(preview.error);return;}
        setTarget((preview.address ?? '')+(config.method==='DELETE'?preview.preview ?? '':''));
        if (config.fileField && !files.length) {setError('请选择要上传的文件。');return;}
        if (!confirmed && !unknown && (config.fileField || config.method==='PUT' || config.method==='DELETE')) {
          setConfirm('test');return;
        }
      }
    }
    pending.current=true;setBusy(action);
    let detail=saved;
    const operation=async <T,>(kind:Action,body:unknown,fn:(key:string)=>Promise<T>)=>{
      const text=JSON.stringify(body);
      const last=uncertain.current;
      const key=last && last.action===kind && last.body===text ? last.key : clientUuid();
      try {
        const response=await fn(key);
        uncertain.current=null;setUnknown(false);return response;
      } catch(cause) {
        if(!(cause instanceof ApiError) || (cause.status>=500 && !cause.code?.startsWith('TOOL_')) || cause.status===408 || cause.code==='TOOL_RESULT_UNKNOWN') {
          uncertain.current={action:kind,body:text,key};setUnknown(true);
        } else { uncertain.current=null;setUnknown(false); }
        throw cause;
      }
    };
    try {
      if (action==='test' && config.fileField && !payload.current) {
        try {
          payload.current=(await sessionFileInput(files,{enabled:true,scriptFiles:true})).attachments;
        } catch(cause) {
          if(active.current)setError((cause as Error).message || '文件读取失败，请重新选择。');
          return;
        }
        if(!active.current)return;
      }
      if (!detail || dirty) {
        const body={...config,name:config.name.trim(),description:config.description.trim(),
          functionName:config.functionName.trim(),inputSchema:objectJson(schema)};
        detail=await operation('save',body,key=>save(body,saved,key));
        if(!active.current)return;
        cache(detail);
        if(!saved)onCreated(detail.id);
      }
      if(!active.current)return;
      const fixed=detail;
      if(action==='test') {
        const attachments=config.fileField ? payload.current : undefined;
        const receipt=await operation('test',[fixed.id,fixed.revision,input,attachments],key=>test(fixed,input,key,attachments));
        if(active.current)setResult(receipt);
      } else if (action==='publish') {
        const published=await operation('publish',[fixed.id,fixed.revision],key=>publish(fixed,key));
        if(!active.current)return;
        cache(published);
        void client.invalidateQueries({queryKey:['agent-resources']});
        setNotice('版本已发布，可在智能体的成员配置中绑定。');
      } else setNotice('草稿已保存');
    } catch(cause) { if(active.current)setError(failure(cause)); }
    finally { pending.current=false;if(active.current)setBusy(undefined); }
  }
  async function chooseFile(file?:File) {
    if(!file || pending.current)return;
    pending.current=true;setBusy('upload');
    try {
      const next=await readFile(file);
      if(next.kind!==kind)throw new Error('请上传与当前工具类型相符的文件。');
      if(active.current){reset();setConfig(old=>({...old,source:next.source}));}
    } catch(cause){setError((cause as Error).message);}
    finally {pending.current=false;setBusy(undefined);if(upload.current)upload.current.value='';}
  }
  const locked=!!busy||unknown;
  const path=schemaOpen?'schema.json':kinds[kind].file;
  return <section className="tt-editor" aria-label="编辑工具">
    {guard}
    <header className="tt-head">
      <Button size="icon" variant="ghost" aria-label="返回工具" disabled={!!busy} onClick={onClose}><ArrowLeft/></Button>
      <ToolIcon kind={kind}/><h2>{config.name || '新建 '+kinds[kind].label+' 工具'}</h2>
      {config.name && <span className="tt-language">{kinds[kind].label}</span>}
      <span className="tt-meta" data-state={dirty?'changed':saved?.status}>
        {dirty?'未保存':saved?statuses[saved.status]:'草稿'}
        {saved?.publishedRevision && ' · v'+saved.publishedRevision}
      </span>
      <div className="tt-actions">
        <Button disabled={locked || !!saved && !dirty} loading={busy==='save'} onClick={()=>void run('save')}>保存草稿</Button>
        <Button variant="default" disabled={locked || saved?.status==='published'&&!dirty} loading={busy==='publish'}
          onClick={()=>{const issue=errorFor(config,schema);if(issue){setError(issue);if(issue.startsWith('入参'))setSchemaOpen(true);}else setConfirm('publish');}}><Send/>发布</Button>
      </div>
    </header>
    {(notice||error||unknown) && <div className={'tt-notice'+(error?' is-error':'')} role={error?'alert':'status'}>
      {error||notice}
      {unknown && <><span>操作结果未确认，核对时会使用原请求号。</span>
        <Button size="sm" disabled={!!busy} onClick={()=>void run(uncertain.current?.action ?? 'save')}>核对结果</Button></>}
      {notice && saved?.status==='published' && <Button size="sm" onClick={()=>onHref('/agents')}>前往 Agent 操场<ArrowRight/></Button>}
      {!unknown && <Button size="icon" aria-label="关闭提示" variant="ghost" onClick={()=>{setNotice('');setError('');}}><X/></Button>}
    </div>}
    <ResizableSplit initial={61} min={44} max={69} label="调整工具配置与试运行宽度" left={
      <section className="tt-info" aria-label="工具配置">
        <div className="tt-heading tt-panel-head">
          <h3><SlidersHorizontal/>工具配置</h3>
          <ToolEnvironment kind={kind}/>
        </div>
        <div className="tt-pane-body">
        <div className="tt-fields">
          <Field label="工具名称"><Input placeholder="例如，查询订单" maxLength={80} value={config.name} disabled={locked} onChange={e=>change({name:e.target.value})}/></Field>
          <Field label="函数名"><Input placeholder="query_order" maxLength={64} value={config.functionName} disabled={locked} onChange={e=>change({functionName:e.target.value})}/></Field>
          <Field label="工具描述"><Textarea rows={2} maxLength={1000} value={config.description} disabled={locked}
            placeholder="说明何时调用这个工具" onChange={e=>change({description:e.target.value})}/></Field>
        </div>
        <div className="tt-tabs">
          <div className="segment" role="group" aria-label="编辑内容">
            <button type="button" className={!schemaOpen?'active':''} aria-pressed={!schemaOpen} onClick={()=>setSchemaOpen(false)}>{http?'请求配置':'代码'}</button>
            <button type="button" className={schemaOpen?'active':''} aria-pressed={schemaOpen} onClick={()=>setSchemaOpen(true)}>入参定义</button>
          </div>
          {http && schemaOpen && <Button size="sm" variant="ghost" onClick={()=>setRawSchema(!rawSchema)}>
            <Code2/>{rawSchema?'字段列表':'JSON Schema'}</Button>}
          {!http && !schemaOpen && <><input hidden ref={upload} type="file" aria-label="替换源文件"
            accept={kind==='node'?'.js,.cjs':'.'+path.split('.').pop()} onChange={e=>void chooseFile(e.target.files?.[0])}/>
            <Button variant="ghost" disabled={locked} size="sm" onClick={()=>upload.current?.click()}><FileUp/>上传文件</Button></>}
        </div>
        {http && !schemaOpen ? <ToolHttp config={config} args={args} schema={schema} files={files} locked={locked} change={change}/>
          : http && !rawSchema ? <ToolFields config={config} schema={schema} locked={locked} onChange={updateDefinition}/>
          : <div className="tt-code-box">
          <div className="tt-file"><Code2/>{path}<span>{bytes(schemaOpen?schema:config.source??'').toLocaleString()} / 16,384 B</span></div>
          <Suspense fallback={<span>正在打开编辑器…</span>}>
            <CodeEditor key={path} path={path} readOnly={locked} value={schemaOpen?schema:config.source??''}
              onSave={()=>{if(!locked)void run('save');}}
              onChange={value=>{if(schemaOpen){reset();setSchema(value);}else change({source:value});}}/>
          </Suspense>
        </div>}
        </div>
      </section>
    } right={
      <section className="tt-test" aria-label="试运行">
        <div className="tt-heading tt-panel-head"><h3><Terminal/>试运行</h3>
          <Button className="tt-example" size="sm" variant="ghost" disabled={locked} onClick={example}>
            <Braces/>生成示例</Button>
          <Button size="sm" disabled={locked} variant="default" loading={busy==='test'}
            onClick={()=>void run('test')}><Play/>{!saved || dirty?'保存并运行':'运行'}</Button></div>
        <div className="tt-pane-body">
        <ToolParams config={config} schema={schema} value={args} locked={locked} onChange={next=>{setArgs(next);reset();}}
          onDefine={()=>{setSchemaOpen(true);setRawSchema(false);}}/>
        {http && config.fileField && <ToolFilePicker files={files} locked={locked} replace={replaceFiles}
          onError={message=>{reset();setError(message);}}/>}
        <div className="tt-heading tt-output-label"><strong>运行结果</strong>
          {result && <span className="tt-success" role="status"><Check/>运行成功 · {result.durationMs} ms</span>}
          {result && <Button size="icon" variant="ghost" aria-label="复制" title="复制结果" onClick={async()=>{
          try {await navigator.clipboard.writeText(pretty(result.result));setNotice('已复制结果');}catch{setError('复制失败，请手动选择结果。');}
        }}><Clipboard/></Button>}</div>
        {result ? <pre className="tt-output">{pretty(result.result)}</pre>:
          <div className="tt-wait"><Terminal/>{busy==='test'?'运行中…':error?'暂无结果':'等待运行'}</div>}
        </div>
      </section>
    }/>
    <Dialog open={confirm==='test'} onOpenChange={open=>{if(!open)setConfirm(undefined);}}><DialogContent className="tt-modal tt-confirm">
      <DialogTitle>{config.fileField?'确认上传并运行？':'确认发送 '+config.method+' 请求？'}</DialogTitle>
      <DialogDescription>{config.fileField ? '试运行会将所选 '+files.length+' 个文件上传到以下接口，请确认有权发送这些文件。'
        : '试运行将实际调用以下接口，可能'+(config.method==='DELETE'?'删除':'修改')+'远端数据。请确认目标地址和测试入参。'}</DialogDescription>
      <p className="tt-target">{config.method} {target}</p>
      {config.fileField && <p className="tt-target">{files.map(f=>f.name).join('、')}</p>}
      <div className="dialog-actions"><Button onClick={()=>setConfirm(undefined)}>取消</Button>
        <Button variant="default" disabled={locked} onClick={()=>void run('test',true)}>确认运行</Button></div>
    </DialogContent></Dialog>
    <Dialog open={confirm==='publish'} onOpenChange={open=>{if(!open)setConfirm(undefined);}}><DialogContent className="tt-modal tt-confirm">
      <DialogTitle>发布「{config.name}」？</DialogTitle>
      <DialogDescription>发布后可在 Agent 操场的成员配置中选择此版本。已绑定的旧版本保持不变。{!result && '当前配置尚未在本页试运行成功。'}</DialogDescription>
      <div className="dialog-actions"><Button onClick={()=>setConfirm(undefined)}>取消</Button>
        <Button variant="default" onClick={()=>void run('publish')}>确认发布</Button></div>
    </DialogContent></Dialog>
  </section>;
}
