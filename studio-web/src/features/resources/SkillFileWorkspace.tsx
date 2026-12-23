import {lazy,Suspense,useEffect,useLayoutEffect,useRef,useState} from 'react';
import {ArrowLeft,ChevronRight,Download,FileCode2,FileText,FolderTree,History,MoreHorizontal,Plus,Save,Settings2,Upload} from 'lucide-react';
import type {SkillDocument,SkillDiagnostic,SkillWorkspaceLimits,SkillWorkspaceStatus,SkillValidation,SkillFormatCandidate} from '@agent-studio/contracts/skill-workspace';
import {Button,Dialog,DialogContent,DialogDescription,DialogTitle,Field,Input,Popover,PopoverContent,PopoverTrigger,Textarea,Tooltip} from '@/shared/ui';
import {NameText} from '@/shared/ui/NameText';
import {MarkdownMessage} from '@/shared/ui/MarkdownMessage';
import {errorText} from '@/shared/api/client';
import {useSkillTrial} from './skill-builder/useSkillTrial';
import {SkillTrialPanel} from './skill-builder/SkillTrialPanel';
import {SkillLimits,SkillDiagnostics} from './SkillFilePanels';
import './styles/scriptWorkspace.css';
import {ResizableSplit} from './ResizableSplit';
const CodeEditor=lazy(()=>import('./CodeEditor').then(module=>({default:module.CodeEditor})));
import {bytesToBase64,downloadSkillFile,fileBytes,filePathConflict,readText,textFile,validFilePath} from './lib/skillFiles';

export function SkillFileWorkspace({evaluationVersion,onEvaluate,draft,onChange,onBack,onSave,onPublish,onValidate,onFormat,onImport,onVersions,onEdit,onCancelEdit,canEdit,status,onExport,limits,readOnly=false,historical,dirty,busy,busyLabel='',unknown,error,message,validation,format,onApplyFormat,onCloseFormat,canPublish,reason,formatAvailable=false}:{evaluationVersion?:string;onEvaluate?:()=>void;draft:SkillDocument;onChange:(doc:SkillDocument)=>void;onBack:()=>void;onSave:()=>void;onPublish:()=>void;onValidate:()=>void;onFormat:(path:string)=>void;onImport:(file:File)=>void;onVersions:()=>void;onEdit:()=>void;onCancelEdit:()=>void;canEdit:boolean;status?:SkillWorkspaceStatus;onExport:()=>void;limits?:SkillWorkspaceLimits;readOnly?:boolean;historical?:string;dirty:boolean;busy:boolean;busyLabel?:string;unknown:boolean;error:string;message:string;validation?:SkillValidation|null;format?:SkillFormatCandidate|null;onApplyFormat:()=>void;onCloseFormat:()=>void;canPublish:boolean;reason?:string;formatAvailable?:boolean}){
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
 const trial=useSkillTrial(draft,runtimeOpen);
 const changeFile=(value:string)=>{if(active)onChange({...draft,files:draft.files.map(file=>file.path===active.path?textFile(file.path,value):file)});};
 const fileOperation=()=>{if(!active&&fileAction!=='new')return;if(fileAction==='delete'){onChange({...draft,files:draft.files.filter(file=>file.path!==active!.path)});setFileAction(null);return;}if(!validFilePath(target)||filePathConflict(target,draft.files,fileAction==='rename'?active?.path:undefined)){setLocalError('路径无效或与已有文件冲突。请使用不含隐藏目录、.. 和反斜线的相对路径。');return;}if(fileAction==='new'){if(limits&&draft.files.length>=limits.maxFiles){setLocalError(`最多 ${limits.maxFiles} 个文件`);return;}onChange({...draft,files:[...draft.files,textFile(target,'')]});}else onChange({...draft,files:draft.files.map(file=>file.path===active!.path?{...file,path:target}:file)});setPath(target);setPreview(false);setFileAction(null);setLocalError('');};
 const addUpload=async(file?:File)=>{if(!file||locked)return;try{if(!limits)throw new Error('文件限制尚未读取，请先保存并读取当前草稿。');if(file.size>limits.maxFileBytes)throw new Error(`单文件不能超过 ${limits.maxFileBytes} 字节`);const folder=active?.path.includes('/')?active.path.slice(0,active.path.lastIndexOf('/')+1):'examples/';const next={path:folder+file.name,contentBase64:bytesToBase64(new Uint8Array(await file.arrayBuffer()))};if(!upload.current)return;if(!validFilePath(next.path))throw new Error('上传文件路径无效');const existing=draft.files.find(f=>f.path===next.path);if(existing){setConflict(next);setRenameUpload(next.path);return;}if(draft.files.length>=limits.maxFiles)throw new Error(`最多 ${limits.maxFiles} 个文件`);if(filePathConflict(next.path,draft.files))throw new Error('文件路径与现有目录冲突');if(draft.files.reduce((n,f)=>n+fileBytes(f).length,0)+file.size>limits.maxTotalBytes)throw new Error(`完整包不能超过 ${limits.maxTotalBytes} 字节`);onChange({...draft,files:[...draft.files,next]});setPath(next.path);setPreview(false);}catch(cause){setLocalError(errorText(cause));}finally{if(upload.current)upload.current.value='';}};
 const applyUpload=(action:'replace'|'rename')=>{if(!conflict||!limits)return;const candidate=action==='rename'?{...conflict,path:renameUpload}:conflict;if(!validFilePath(candidate.path)||(action==='rename'&&filePathConflict(candidate.path,draft.files))){setLocalError('请填写不冲突的合法路径');return;}const files=action==='replace'?draft.files.map(f=>f.path===candidate.path?candidate:f):[...draft.files,candidate];if(files.length>limits.maxFiles){setLocalError(`最多 ${limits.maxFiles} 个文件`);return;}if(files.reduce((n,f)=>n+fileBytes(f).length,0)>limits.maxTotalBytes){setLocalError('文件总大小超过限制');return;}onChange({...draft,files});setPath(candidate.path);setConflict(null);setLocalError('');};
 const navigateIssue=(issue:SkillDiagnostic)=>{setPath(issue.path);setPreview(false);setJump({path:issue.path,number:issue.line,column:issue.column,token:Date.now()});};
 const binaryHref=active&&content===null?`data:${/\.png$/i.test(active.path)?'image/png':/\.jpe?g$/i.test(active.path)?'image/jpeg':/\.webp$/i.test(active.path)?'image/webp':'application/octet-stream'};base64,${active.contentBase64}`:'';
 const stateLabel=historical?`历史版本 v${historical}`:dirty?'未保存':
  status==='published'?`已发布 · v${evaluationVersion}`:status==='modified'?'有未发布修改':'已保存草稿';
 const publishButton=<Button variant="default"
  disabled={busy||unknown||dirty||!canPublish}
  onClick={onPublish}>发布</Button>;
 return <section className="rw-workspace rw-skill-detail" aria-label="Skill 文件工作区">
 <header className="rw-workspace-header">
  <div className="rw-skill-identity">
   <Button variant="ghost" onClick={onBack}><ArrowLeft/>返回</Button>
   <span className="studio-resource-icon"><FileText aria-hidden="true"/></span>
   <h1><NameText name={draft.name||'新建 Skill'}/></h1>
   <span className="rw-status" data-status={historical?'history':dirty?'modified':status}>{stateLabel}</span>
  </div>
  <div className="rw-skill-tools">
   {canEdit&&<div className="rw-skill-actions">
    {readOnly&&!historical&&publishButton}
    {readOnly
    ? <Button disabled={busy||unknown} onClick={onEdit}>{historical?'基于此版本编辑':'编辑'}</Button>
    : <Button disabled={busy||unknown} onClick={onCancelEdit}>取消编辑</Button>}
   </div>}
   {canEdit&&!historical&&<Tooltip content="运行设置"><Button className="rw-skill-tool" aria-label="运行设置" onClick={()=>setRuntimeOpen(true)}><Settings2/><span>运行设置</span></Button></Tooltip>}
   <Tooltip content="导出 JSON"><Button className="rw-skill-tool" aria-label="导出 JSON" disabled={busy||unknown||dirty} onClick={onExport}><Download/><span>导出 JSON</span></Button></Tooltip>
   <Tooltip content="版本记录"><Button className="rw-skill-tool" aria-label="版本记录" onClick={onVersions}><History/><span>版本记录</span></Button></Tooltip>
   {readOnly&&onEvaluate&&<Button disabled={busy||unknown} onClick={onEvaluate}>功能评测 · v{evaluationVersion}</Button>}
  </div>
 </header>
 {(error||localError||message)&&<p className="rw-feedback" role={error||localError?'alert':'status'}>{error||localError||message}</p>}
 <ResizableSplit initial={260} min={200} max={420} pixels label="调整文件栏宽度" left={<aside className="rw-file-sidebar"><header><strong><FolderTree/> 文件 <small>{draft.files.length} 个</small></strong><div className="rw-inline-actions"><Tooltip content="新建文件"><Button variant="ghost" size="icon" aria-label="新建 Skill 文件" disabled={locked} onClick={()=>{setFileAction('new');setTarget('');setLocalError('');}}><Plus/></Button></Tooltip><Tooltip content="上传示例文件"><Button variant="ghost" size="icon" aria-label="上传 Skill 文件" disabled={locked||!limits} onClick={()=>upload.current?.click()}><Upload/></Button></Tooltip><Button variant="ghost" disabled={locked||dirty||!limits} onClick={()=>archive.current?.click()}>导入包</Button></div><input hidden type="file" ref={upload} onChange={e=>void addUpload(e.target.files?.[0])}/><input hidden type="file" ref={archive} accept=".json,.zip,application/json,application/zip" onChange={e=>{const file=e.target.files?.[0];e.target.value='';if(file)onImport(file);}}/></header><nav className="rw-file-list" aria-label="当前 Skill 文件">{draft.files.map(file=><button key={file.path} aria-current={file.path===active?.path} onClick={()=>{setPath(file.path);setPreview(false);setJump(undefined);}} style={{paddingLeft:8+Math.min(file.path.split('/').length-1,5)*12}}>{file.path.endsWith('.py')?<FileCode2/>:<FileText/>}<span>{file.path}</span></button>)}</nav><SkillLimits limits={limits}/>
 </aside>} right={<main className="rw-editor-main">
  <details className="rw-metadata" open>
   <summary><ChevronRight aria-hidden="true"/>Skill 配置</summary>
   <div className="rw-form-grid">
    <Field label="Skill 名称">
     <Input aria-label="Skill 名称" value={draft.name} disabled={locked} maxLength={120} onChange={e=>onChange({...draft,name:e.target.value})}/>
    </Field>
    <Field label="摘要">
     <Textarea aria-label="摘要" rows={2} maxLength={500} value={draft.description} disabled={locked}
       placeholder="说明这个 Skill 的用途和适用场景" onChange={e=>onChange({...draft,description:e.target.value})}/>
    </Field>
   </div>
  </details>
  <div className="rw-editor-body" ref={editorBody}>
   <div className="rw-file-pane">
   <header className="rw-file-header"><strong>{active?.path??'尚无文件'}</strong><span className="rw-spacer"/>{active?.path.endsWith('.md')&&<div className="rw-segmented"><Button variant="ghost" aria-pressed={!preview} onClick={()=>setPreview(false)}>源码</Button><Button variant="ghost" aria-pressed={preview} onClick={()=>setPreview(true)}>预览</Button></div>}{active&&<Popover><PopoverTrigger asChild><Button variant="ghost" size="icon" aria-label="文件操作"><MoreHorizontal/></Button></PopoverTrigger><PopoverContent><div className="rw-inline-actions"><Button disabled={locked} onClick={()=>{setFileAction('rename');setTarget(active.path);setLocalError('');}}>重命名</Button><Button disabled={locked} onClick={()=>{setFileAction('delete');setLocalError('');}}>删除</Button><Button onClick={()=>downloadSkillFile(active)}><Download/>下载</Button></div></PopoverContent></Popover>}</header>{active?content!==null?preview?<div className="rw-markdown"><MarkdownMessage text={content}/></div>:<Suspense fallback={<div className="rw-state" role="status">正在加载编辑器…</div>}><CodeEditor path={active.path} value={content} readOnly={locked} line={jump?.path===active.path?jump:undefined} onChange={changeFile} onSave={locked||!dirty?undefined:onSave}/></Suspense>:<div className="rw-binary"><strong>{active.path}</strong><span className="rw-muted">二进制文件 · {fileBytes(active).length} 字节</span>{/\.(png|jpe?g|webp)$/i.test(active.path)&&<img src={binaryHref} alt={active.path}/>}<Button onClick={()=>downloadSkillFile(active)}><Download/>下载文件</Button></div>:<div className="rw-state">新建文件或上传示例文件</div>}<footer className="rw-code-footer">{content!==null?`${content.split('\n').length} 行 · UTF-8`:'二进制内容'}{readOnly?' · 只读':''}</footer>
   </div>
   {showChecks&&<SkillDiagnostics validation={validation} checking={checking} files={draft.files}
    onNavigate={navigateIssue} onClose={()=>{
      setChecksOpen(false);
      editorBody.current?.scrollIntoView?.({block:'nearest'});
    }} onSettings={canEdit?()=>setRuntimeOpen(true):undefined}/>}
  </div>
 </main>}/>
 <Dialog open={runtimeOpen} onOpenChange={open=>{if(!trial.busy)setRuntimeOpen(open);}}>
  <DialogContent className="rw-modal rw-skill-runtime">
   <DialogTitle>运行设置</DialogTitle>
   <DialogDescription>手动试跑当前文件。Agent 会根据 SKILL.md 和文件内容决定是否使用脚本。</DialogDescription>
   <div className="sb-checks">
    <SkillTrialPanel trial={trial} doc={draft} disabled={busy||unknown}/>
   </div>
   <div className="rw-modal-actions"><Button disabled={trial.busy} onClick={()=>setRuntimeOpen(false)}>完成</Button></div>
  </DialogContent>
 </Dialog>
 <footer className="rw-workspace-footer"><span className="rw-muted">{reason|| (historical?'历史版本不可改写':dirty?'有未保存修改':'草稿与发布版本分别保存')}</span><span className="rw-spacer"/>{!readOnly&&<><Button loading={busy&&busyLabel==='校验文件'} loadingLabel="校验中…" disabled={busy||unknown||dirty||!limits} onClick={()=>{setChecksOpen(true);onValidate();}}>校验</Button><Button disabled={busy||unknown||dirty||!formatAvailable||!active?.path.endsWith('.py')} onClick={()=>active&&onFormat(active.path)}>格式化</Button><Button loading={busy&&busyLabel==='保存草稿'} loadingLabel="保存中…" disabled={busy||(!dirty&&!unknown)} onClick={onSave}><Save/>{unknown?'核对原保存':'保存草稿'}</Button>{publishButton}</>}</footer>
 <Dialog open={fileAction!==null} onOpenChange={open=>{if(!open)setFileAction(null);}}><DialogContent className="rw-modal"><DialogTitle>{fileAction==='delete'?'删除文件':fileAction==='rename'?'重命名文件':'新建文件'}</DialogTitle><DialogDescription>{fileAction==='delete'?`将从当前草稿移除 ${active?.path}，历史版本不变。${active?.path==='SKILL.md'?'发布前需补齐 SKILL.md。':''}`:'目录由相对路径自动生成。'}</DialogDescription>{fileAction!=='delete'&&<Input aria-label="Skill 文件路径" value={target} onChange={e=>setTarget(e.target.value)} placeholder="examples/input.json"/>}{localError&&<p role="alert">{localError}</p>}<div className="rw-modal-actions"><Button onClick={()=>setFileAction(null)}>取消</Button><Button variant="default" onClick={fileOperation}>确认</Button></div></DialogContent></Dialog>
 <Dialog open={Boolean(conflict)} onOpenChange={open=>{if(!open)setConflict(null);}}><DialogContent className="rw-modal"><DialogTitle>文件已存在</DialogTitle><DialogDescription>选择替换、另存路径或跳过。不会静默覆盖当前文件。</DialogDescription><p>{conflict?.path}</p><Input aria-label="上传文件新路径" value={renameUpload} onChange={e=>setRenameUpload(e.target.value)}/>{localError&&<p role="alert">{localError}</p>}<div className="rw-modal-actions"><Button onClick={()=>setConflict(null)}>跳过</Button><Button onClick={()=>applyUpload('rename')}>重命名添加</Button><Button variant="default" onClick={()=>applyUpload('replace')}>替换</Button></div></DialogContent></Dialog>
 <Dialog open={Boolean(format)} onOpenChange={open=>{if(!open)onCloseFormat();}}><DialogContent className="rw-modal"><DialogTitle>格式化差异 · {format?.path}</DialogTitle><DialogDescription>仅在确认后修改当前草稿，不自动保存或发布。</DialogDescription><div className="rw-diff"><pre>{format?.before}</pre><pre>{format?.after}</pre></div><div className="rw-modal-actions"><Button onClick={onCloseFormat}>取消</Button><Button variant="default" disabled={dirty||!format?.changed} onClick={onApplyFormat}>应用到草稿</Button></div></DialogContent></Dialog>
 </section>;
}
