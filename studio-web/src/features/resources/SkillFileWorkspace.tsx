import {lazy,Suspense,useEffect,useLayoutEffect,useRef,useState} from 'react';
import {ArrowLeft,Download,FileCode2,FileText,FolderTree,History,MoreHorizontal,Plus,Save,Settings2,Upload} from 'lucide-react';
import type {SkillDocument,SkillDiagnostic,SkillWorkspaceLimits,SkillValidation,SkillFormatCandidate} from '@agent-studio/contracts/skill-workspace';
import {Button,Dialog,DialogContent,DialogDescription,DialogTitle,Field,Input,Popover,PopoverContent,PopoverTrigger,Select,Textarea,Tooltip} from '@/shared/ui';
import {NameText} from '@/shared/ui/NameText';
import {MarkdownMessage} from '@/shared/ui/MarkdownMessage';
import {errorText,type Actor} from '@/shared/api/client';
import {useQuery,useQueryClient} from '@tanstack/react-query';
import {scriptPolicies} from './api/skillApi';
import {soleDraftPolicy} from './lib/skillExecution';
import {SkillLimits,SkillDiagnostics} from './SkillFilePanels';
import './styles/scriptWorkspace.css';
import {ResizableSplit} from './ResizableSplit';
const CodeEditor=lazy(()=>import('./CodeEditor').then(module=>({default:module.CodeEditor})));
import {bytesToBase64,downloadSkillFile,fileBytes,filePathConflict,readText,textFile,validFilePath} from './lib/skillFiles';

export function SkillFileWorkspace({newDraft=false,evaluationVersion,onEvaluate,draft,onChange,onBack,onSave,onPublish,onValidate,onFormat,onImport,onVersions,onEdit,onExport,limits,readOnly=false,historical,dirty,busy,busyLabel='',unknown,error,message,validation,format,onApplyFormat,onCloseFormat,canPublish,reason,packageHash,formatAvailable=false}:{newDraft?:boolean;evaluationVersion?:string;onEvaluate?:()=>void;draft:SkillDocument;onChange:(doc:SkillDocument)=>void;onBack:()=>void;onSave:()=>void;onPublish:()=>void;onValidate:()=>void;onFormat:(path:string)=>void;onImport:(file:File)=>void;onVersions:()=>void;onEdit:()=>void;onExport:()=>void;limits?:SkillWorkspaceLimits;readOnly?:boolean;historical?:string;dirty:boolean;busy:boolean;busyLabel?:string;unknown:boolean;error:string;message:string;validation?:SkillValidation|null;format?:SkillFormatCandidate|null;onApplyFormat:()=>void;onCloseFormat:()=>void;canPublish:boolean;reason?:string;packageHash?:string;formatAvailable?:boolean}){
 const [path,setPath]=useState('SKILL.md'),[preview,setPreview]=useState(false),[fileAction,setFileAction]=useState<'new'|'rename'|'delete'|null>(null),[target,setTarget]=useState(''),[localError,setLocalError]=useState(''),[jump,setJump]=useState<{path:string;number:number;column:number;token:number}>(),[conflict,setConflict]=useState<{path:string;contentBase64:string}|null>(null),[renameUpload,setRenameUpload]=useState('');
 const [runtimeOpen,setRuntimeOpen]=useState(false);
 const [checksOpen,setChecksOpen]=useState(false);
 const editorBody=useRef<HTMLDivElement>(null);
 const checking=busy && busyLabel==='校验文件';
 const showChecks=checksOpen && !historical && !dirty && (checking || !!validation);
 useEffect(()=>{if(dirty||historical)setChecksOpen(false);},[dirty,historical]);
 useLayoutEffect(()=>{
  if(showChecks)editorBody.current?.querySelector('.rw-skill-checks')?.scrollIntoView?.({block:'nearest'});
 },[showChecks,checking]);
 const upload=useRef<HTMLInputElement>(null),archive=useRef<HTMLInputElement>(null);const active=draft.files.find(file=>file.path===path)??draft.files[0];
 useEffect(()=>{if(!draft.files.some(file=>file.path===path))setPath(draft.files[0]?.path??'SKILL.md');},[draft.files,path]);
 const content=active?readText(active):null,locked=readOnly||busy||unknown;
 const script=draft.skillType==='script';
 const actor=useQueryClient().getQueryData<Actor>(['actor']);
 const policies=useQuery({
  queryKey:['skill-script-policies',actor?.userId,actor?.workspaceId],
  queryFn:({signal})=>scriptPolicies(signal),enabled:script,retry:false,
 });
 const items=!policies.isError&&policies.data?.status==='configured'?policies.data.items:[];
 const policy=items.find(item=>item.id===draft.policyVersionId);
 const initialPolicy=soleDraftPolicy(items);
 const hadPolicy=useRef(false);
 useEffect(()=>{
  if(!newDraft||!script||historical||locked)return;
  if(draft.policyVersionId)hadPolicy.current=true;
  if(hadPolicy.current||policies.isFetching||!initialPolicy)return;
  hadPolicy.current=true;
  onChange({...draft,policyVersionId:initialPolicy});
 },[newDraft,script,historical,locked,draft,policies.isFetching,initialPolicy,onChange]);
 const scriptReason=!script||readOnly?undefined:
  policies.isPending?'正在读取执行环境…':policies.isError?'执行环境读取失败，可先保存草稿':
  !items.length?'当前空间未配置脚本沙箱，可先保存草稿，待环境可用后重新校验':
  !policy?draft.policyVersionId?'原执行环境已不可用，请在运行设置中选择当前空间的有效环境并重新校验':'请在运行设置中选择执行环境':!draft.entrypoint?'请在运行设置中选择 Python 入口':
  dirty?'已修改，请保存草稿后重新校验':validation&&!validation.valid?'校验未通过，请修复后重新校验':'发布前将重新校验脚本和执行环境';
 const changeFile=(value:string)=>{if(active)onChange({...draft,files:draft.files.map(file=>file.path===active.path?textFile(file.path,value):file)});};
 const fileOperation=()=>{if(!active&&fileAction!=='new')return;if(fileAction==='delete'){onChange({...draft,files:draft.files.filter(file=>file.path!==active!.path),...(draft.entrypoint===active!.path?{entrypoint:''}:{})});setFileAction(null);return;}if(!validFilePath(target)||filePathConflict(target,draft.files,fileAction==='rename'?active?.path:undefined)){setLocalError('路径无效或与已有文件冲突。请使用不含隐藏目录、.. 和反斜线的相对路径。');return;}if(fileAction==='new'){if(limits&&draft.files.length>=limits.maxFiles){setLocalError(`最多 ${limits.maxFiles} 个文件`);return;}onChange({...draft,files:[...draft.files,textFile(target,'')]});}else onChange({...draft,files:draft.files.map(file=>file.path===active!.path?{...file,path:target}:file),...(draft.entrypoint===active!.path?{entrypoint:target}:{})});setPath(target);setPreview(false);setFileAction(null);setLocalError('');};
 const addUpload=async(file?:File)=>{if(!file||locked)return;try{if(!limits)throw new Error('文件限制尚未读取，请先保存并读取当前草稿。');if(file.size>limits.maxFileBytes)throw new Error(`单文件不能超过 ${limits.maxFileBytes} 字节`);const folder=active?.path.includes('/')?active.path.slice(0,active.path.lastIndexOf('/')+1):'examples/';const next={path:folder+file.name,contentBase64:bytesToBase64(new Uint8Array(await file.arrayBuffer()))};if(!validFilePath(next.path))throw new Error('上传文件路径无效');const existing=draft.files.find(f=>f.path===next.path);if(existing){setConflict(next);setRenameUpload(next.path);return;}if(draft.files.length>=limits.maxFiles)throw new Error(`最多 ${limits.maxFiles} 个文件`);if(filePathConflict(next.path,draft.files))throw new Error('文件路径与现有目录冲突');if(draft.files.reduce((n,f)=>n+fileBytes(f).length,0)+file.size>limits.maxTotalBytes)throw new Error(`完整包不能超过 ${limits.maxTotalBytes} 字节`);onChange({...draft,files:[...draft.files,next]});setPath(next.path);setPreview(false);}catch(cause){setLocalError(errorText(cause));}finally{if(upload.current)upload.current.value='';}};
 const applyUpload=(action:'replace'|'rename')=>{if(!conflict||!limits)return;const candidate=action==='rename'?{...conflict,path:renameUpload}:conflict;if(!validFilePath(candidate.path)||(action==='rename'&&filePathConflict(candidate.path,draft.files))){setLocalError('请填写不冲突的合法路径');return;}const files=action==='replace'?draft.files.map(f=>f.path===candidate.path?candidate:f):[...draft.files,candidate];if(files.length>limits.maxFiles){setLocalError(`最多 ${limits.maxFiles} 个文件`);return;}if(files.reduce((n,f)=>n+fileBytes(f).length,0)>limits.maxTotalBytes){setLocalError('文件总大小超过限制');return;}onChange({...draft,files});setPath(candidate.path);setConflict(null);setLocalError('');};
 const navigateIssue=(issue:SkillDiagnostic)=>{setPath(issue.path);setPreview(false);setJump({path:issue.path,number:issue.line,column:issue.column,token:Date.now()});};
 const binaryHref=active&&content===null?`data:${/\.png$/i.test(active.path)?'image/png':/\.jpe?g$/i.test(active.path)?'image/jpeg':/\.webp$/i.test(active.path)?'image/webp':'application/octet-stream'};base64,${active.contentBase64}`:'';
 return <section className={'rw-workspace rw-skill-detail'+(script?' rw-script-workspace':'')} aria-label="Skill 文件工作区"><header className="rw-workspace-header"><Button variant="ghost" onClick={onBack}><ArrowLeft/>返回</Button><h1><NameText name={draft.name||'新建 Skill'}/></h1><span className="rw-status">{historical?`历史版本 v${historical}`:dirty?'未保存':'已保存草稿'}</span><span className="rw-spacer"/>{readOnly&&<Button onClick={onEdit}>{historical?'基于此版本编辑':'编辑'}</Button>}{script&&<Button onClick={()=>setRuntimeOpen(true)}><Settings2/>运行设置</Button>}<Button disabled={busy||unknown||dirty} onClick={onExport}><Download/>导出 JSON</Button><Button onClick={onVersions}><History/>版本记录</Button>{readOnly&&onEvaluate&&<Button disabled={busy||unknown} onClick={onEvaluate}>功能评测 · v{evaluationVersion}</Button>}</header>{(error||localError||message)&&<p className="rw-feedback" role={error||localError?'alert':'status'}>{error||localError||message}</p>}
 <ResizableSplit initial={260} min={200} max={420} pixels label="调整文件栏宽度" left={<aside className="rw-file-sidebar"><header><strong><FolderTree/> 文件 <small>{draft.files.length} 个</small></strong><div className="rw-inline-actions"><Tooltip content="新建文件"><Button variant="ghost" size="icon" aria-label="新建 Skill 文件" disabled={locked} onClick={()=>{setFileAction('new');setTarget('');setLocalError('');}}><Plus/></Button></Tooltip><Tooltip content="上传示例文件"><Button variant="ghost" size="icon" aria-label="上传 Skill 文件" disabled={locked||!limits} onClick={()=>upload.current?.click()}><Upload/></Button></Tooltip><Button variant="ghost" disabled={locked||dirty||!limits} onClick={()=>archive.current?.click()}>导入包</Button></div><input hidden type="file" ref={upload} onChange={e=>void addUpload(e.target.files?.[0])}/><input hidden type="file" ref={archive} accept=".json,.zip,application/json,application/zip" onChange={e=>{const file=e.target.files?.[0];e.target.value='';if(file)onImport(file);}}/></header><nav className="rw-file-list" aria-label="当前 Skill 文件">{draft.files.map(file=><button key={file.path} aria-current={file.path===active?.path} onClick={()=>{setPath(file.path);setPreview(false);setJump(undefined);}} style={{paddingLeft:8+Math.min(file.path.split('/').length-1,5)*12}}>{file.path.endsWith('.py')?<FileCode2/>:<FileText/>}<span>{file.path}</span></button>)}</nav><SkillLimits limits={limits}/>
 </aside>} right={<main className="rw-editor-main">
  <details className="rw-metadata" open>
   <summary>Skill 配置 · {script?'脚本型':'指令型'}</summary>
   <div className="rw-form-grid">
    <Field label="Skill 名称">
     <Input aria-label="Skill 名称" value={draft.name} disabled={locked} maxLength={120} onChange={e=>onChange({...draft,name:e.target.value})}/>
    </Field>
    {script&&<Field label="Python 版本"><Select aria-label="Python 版本" value={draft.pythonTarget??''} disabled={locked} onValueChange={v=>onChange({...draft,pythonTarget:v as SkillDocument['pythonTarget']})}><option value="">选择目标版本</option>{['py37','py38','py39','py310','py311','py312','py313','py314'].map(v=><option key={v} value={v}>{v.replace('py3','Python 3.')}</option>)}</Select></Field>}
    <Field label="摘要">
     <Textarea aria-label="摘要" rows={2} maxLength={500} value={draft.description} disabled={locked}
       placeholder="说明这个 Skill 的用途和适用场景" onChange={e=>onChange({...draft,description:e.target.value})}/>
    </Field>
   </div>
  </details>
  <div className="rw-editor-body" ref={editorBody}>
   <div className="rw-file-pane">
   <header className="rw-file-header"><strong>{active?.path??'尚无文件'}</strong><span className="rw-spacer"/>{active?.path.endsWith('.md')&&<div className="rw-segmented"><Button variant="ghost" aria-pressed={!preview} onClick={()=>setPreview(false)}>源码</Button><Button variant="ghost" aria-pressed={preview} onClick={()=>setPreview(true)}>预览</Button></div>}{active&&<Popover><PopoverTrigger asChild><Button variant="ghost" size="icon" aria-label="文件操作"><MoreHorizontal/></Button></PopoverTrigger><PopoverContent><div className="rw-inline-actions"><Button disabled={locked} onClick={()=>{setFileAction('rename');setTarget(active.path);setLocalError('');}}>重命名</Button><Button disabled={locked} onClick={()=>{setFileAction('delete');setLocalError('');}}>删除</Button><Button onClick={()=>downloadSkillFile(active)}><Download/>下载</Button></div></PopoverContent></Popover>}</header>{active?content!==null?preview?<div className="rw-markdown"><MarkdownMessage text={content}/></div>:<Suspense fallback={<div className="rw-state" role="status">正在加载编辑器…</div>}><CodeEditor path={active.path} value={content} readOnly={locked} line={jump?.path===active.path?jump:undefined} onChange={changeFile} onSave={onSave}/></Suspense>:<div className="rw-binary"><strong>{active.path}</strong><span className="rw-muted">二进制文件 · {fileBytes(active).length} 字节</span>{/\.(png|jpe?g|webp)$/i.test(active.path)&&<img src={binaryHref} alt={active.path}/>}<Button onClick={()=>downloadSkillFile(active)}><Download/>下载文件</Button></div>:<div className="rw-state">新建文件或上传示例文件</div>}<footer className="rw-code-footer">{content!==null?`${content.split('\n').length} 行 · UTF-8`:'二进制内容'}{readOnly?' · 只读':''}</footer>
   </div>
   {showChecks&&<SkillDiagnostics validation={validation} checking={checking} files={draft.files}
    onNavigate={navigateIssue} onClose={()=>{
      setChecksOpen(false);
      editorBody.current?.scrollIntoView?.({block:'nearest'});
    }} onSettings={script?()=>setRuntimeOpen(true):undefined}/>}
  </div>
 </main>}/>
 {script&&<Dialog open={runtimeOpen} onOpenChange={setRuntimeOpen}>
  <DialogContent className="rw-modal rw-skill-runtime">
   <DialogTitle>运行设置</DialogTitle>
   <DialogDescription>脚本仅在独立禁网沙箱中运行。入口和执行环境随草稿保存，修改后请重新校验。</DialogDescription>
   <div className="rw-form-grid">
    <Field label="Python 入口"><Select aria-label="Python 入口" value={draft.entrypoint??''} disabled={locked} onValueChange={entrypoint=>onChange({...draft,entrypoint})}><option value="">选择入口文件</option>{draft.files.filter(f=>f.path.endsWith('.py')).map(f=><option value={f.path} key={f.path}>{f.path}</option>)}</Select></Field>
 <Field label="执行环境">
  <Select aria-label="执行环境" value={draft.policyVersionId??''} disabled={locked||!items.length}
   onValueChange={policyVersionId=>{hadPolicy.current=true;onChange({...draft,policyVersionId});}}>
   <option value="">{policies.isPending?'正在读取…':policies.isError?'读取失败':items.length?'选择执行环境':'暂无执行环境'}</option>
   {draft.policyVersionId&&!policy&&<option disabled value={draft.policyVersionId}>{draft.policyVersionId} · {policies.isPending||policies.isError?'待核对':'不可用'}</option>}
   {items.map(item=><option key={item.id} value={item.id}>{item.name} · {item.id}</option>)}
  </Select>
 </Field>
 {!historical&&<Field label="脚本包校验值 · packageHash">
  <Input readOnly aria-label="packageHash" value={packageHash??''} placeholder={dirty?'保存草稿后显示':'暂无摘要'}
   onFocus={event=>event.currentTarget.select()} />
 </Field>}
 <div className="rw-inline-actions">
  {policies.isError&&<span role="alert">执行环境读取失败</span>}
  <Button disabled={busy||policies.isFetching} onClick={()=>void policies.refetch()}>刷新环境</Button>
 </div>

   </div>
   <div className="rw-modal-actions"><Button onClick={()=>setRuntimeOpen(false)}>完成</Button></div>
  </DialogContent>
 </Dialog>}
 <footer className="rw-workspace-footer"><span className="rw-muted">{scriptReason||reason|| (historical?'历史版本不可改写':dirty?'有未保存修改':'草稿与发布版本分别保存')}</span><span className="rw-spacer"/>{!readOnly&&<><Button loading={busy&&busyLabel==='校验文件'} loadingLabel="校验中…" disabled={busy||unknown||dirty||!limits} onClick={()=>{setChecksOpen(true);onValidate();}}>校验</Button><Button disabled={busy||unknown||dirty||!formatAvailable||!active?.path.endsWith('.py')} onClick={()=>active&&onFormat(active.path)}>格式化</Button><Button loading={busy&&busyLabel==='保存草稿'} loadingLabel="保存中…" disabled={busy||(!dirty&&!unknown)} onClick={onSave}><Save/>{unknown?'核对原保存':'保存草稿'}</Button><Button variant="default" disabled={busy||unknown||dirty||!canPublish||(script&&(!policy||!draft.entrypoint))} onClick={onPublish}>发布</Button></>}</footer>
 <Dialog open={fileAction!==null} onOpenChange={open=>{if(!open)setFileAction(null);}}><DialogContent className="rw-modal"><DialogTitle>{fileAction==='delete'?'删除文件':fileAction==='rename'?'重命名文件':'新建文件'}</DialogTitle><DialogDescription>{fileAction==='delete'?`将从当前草稿移除 ${active?.path}，历史版本不变。${active?.path==='SKILL.md'?'发布前需补齐 SKILL.md。':''}`:'目录由相对路径自动生成。修改入口文件路径会同步更新入口配置。'}</DialogDescription>{fileAction!=='delete'&&<Input aria-label="Skill 文件路径" value={target} onChange={e=>setTarget(e.target.value)} placeholder="examples/input.json"/>}{localError&&<p role="alert">{localError}</p>}<div className="rw-modal-actions"><Button onClick={()=>setFileAction(null)}>取消</Button><Button variant="default" onClick={fileOperation}>确认</Button></div></DialogContent></Dialog>
 <Dialog open={Boolean(conflict)} onOpenChange={open=>{if(!open)setConflict(null);}}><DialogContent className="rw-modal"><DialogTitle>文件已存在</DialogTitle><DialogDescription>选择替换、另存路径或跳过。不会静默覆盖当前文件。</DialogDescription><p>{conflict?.path}</p><Input aria-label="上传文件新路径" value={renameUpload} onChange={e=>setRenameUpload(e.target.value)}/>{localError&&<p role="alert">{localError}</p>}<div className="rw-modal-actions"><Button onClick={()=>setConflict(null)}>跳过</Button><Button onClick={()=>applyUpload('rename')}>重命名添加</Button><Button variant="default" onClick={()=>applyUpload('replace')}>替换</Button></div></DialogContent></Dialog>
 <Dialog open={Boolean(format)} onOpenChange={open=>{if(!open)onCloseFormat();}}><DialogContent className="rw-modal"><DialogTitle>格式化差异 · {format?.path}</DialogTitle><DialogDescription>仅在确认后修改当前草稿，不自动保存或发布。</DialogDescription><div className="rw-diff"><pre>{format?.before}</pre><pre>{format?.after}</pre></div><div className="rw-modal-actions"><Button onClick={onCloseFormat}>取消</Button><Button variant="default" disabled={dirty||!format?.changed} onClick={onApplyFormat}>应用到草稿</Button></div></DialogContent></Dialog>
 </section>;
}
