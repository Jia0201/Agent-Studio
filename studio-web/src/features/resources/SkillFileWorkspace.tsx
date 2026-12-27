import {lazy,Suspense,useEffect,useRef,useState} from 'react';
import {ArrowLeft,Download,FileCode2,FileText,FolderTree,History,MoreHorizontal,Pencil,Plus,Upload} from 'lucide-react';
import type {SkillDocument,SkillWorkspaceLimits,SkillWorkspaceStatus} from '@agent-studio/contracts/skill-workspace';
import {Button,Dialog,DialogContent,DialogDescription,DialogTitle,Field,Input,Popover,PopoverContent,PopoverTrigger,Textarea,Tooltip} from '@/shared/ui';
import {NameText} from '@/shared/ui/NameText';
import {MarkdownMessage} from '@/shared/ui/MarkdownMessage';
import {errorText} from '@/shared/api/client';
import {SkillLimits} from './SkillFilePanels';
import './styles/scriptWorkspace.css';
const CodeEditor=lazy(()=>import('./CodeEditor').then(module=>({default:module.CodeEditor})));
import {bytesToBase64,downloadSkillFile,fileBytes,filePathConflict,readText,textFile,validFilePath} from './lib/skillFiles';

type SkillFileWorkspaceProps = {
 draft: SkillDocument;
 status?: SkillWorkspaceStatus;
 publishedVersion?: string;
 historical?: string;
 limits?: SkillWorkspaceLimits;
 canEdit: boolean;
 canPublish: boolean;
 readOnly: boolean;
 dirty: boolean;
 busy: boolean;
 busyLabel: string;
 unknown: boolean;
 error: string;
 message: string;
 onSummaryChange: (description:string)=>void;
 onChange: (doc:SkillDocument)=>void;
 onBack: ()=>void;
 onSave: ()=>void;
 onPublish: ()=>void;
 onImport: (file:File)=>void;
 onVersions: ()=>void;
 onEdit: ()=>void;
 onCancelEdit: ()=>void;
 onExport: ()=>void;
};

export function SkillFileWorkspace({
 draft,status,publishedVersion,historical,limits,canEdit,canPublish,readOnly,dirty,busy,busyLabel,
 unknown,error,message,onSummaryChange,onChange,onBack,onSave,onPublish,onImport,
 onVersions,onEdit,onCancelEdit,onExport,
}: SkillFileWorkspaceProps){
 const [path,setPath]=useState('SKILL.md'),[preview,setPreview]=useState(false),[fileAction,setFileAction]=useState<'new'|'rename'|'delete'|null>(null),[target,setTarget]=useState(''),[localError,setLocalError]=useState(''),[conflict,setConflict]=useState<{path:string;contentBase64:string}|null>(null),[renameUpload,setRenameUpload]=useState('');
 const [renaming,setRenaming]=useState(false);
 const previousTitle=useRef(draft.name);
 useEffect(()=>{if(readOnly)setRenaming(false);},[readOnly]);
 const upload=useRef<HTMLInputElement>(null),archive=useRef<HTMLInputElement>(null);const active=draft.files.find(file=>file.path===path)??draft.files[0];
 useEffect(()=>{if(!draft.files.some(file=>file.path===path))setPath(draft.files[0]?.path??'SKILL.md');},[draft.files,path]);
 const content=active?readText(active):null,locked=readOnly||busy||unknown;
 const changeFile=(value:string)=>{if(active)onChange({...draft,files:draft.files.map(file=>file.path===active.path?textFile(file.path,value):file)});};
 const fileOperation=()=>{if(!active&&fileAction!=='new')return;if(fileAction==='delete'){onChange({...draft,files:draft.files.filter(file=>file.path!==active!.path)});setFileAction(null);return;}if(!validFilePath(target)||filePathConflict(target,draft.files,fileAction==='rename'?active?.path:undefined)){setLocalError('路径无效或与已有文件冲突。请使用不含隐藏目录、.. 和反斜线的相对路径。');return;}if(fileAction==='new'){if(limits&&draft.files.length>=limits.maxFiles){setLocalError(`最多 ${limits.maxFiles} 个文件`);return;}onChange({...draft,files:[...draft.files,textFile(target,'')]});}else onChange({...draft,files:draft.files.map(file=>file.path===active!.path?{...file,path:target}:file)});setPath(target);setPreview(false);setFileAction(null);setLocalError('');};
 const addUpload=async(file?:File)=>{if(!file||locked)return;try{if(!limits)throw new Error('文件限制尚未读取，请先保存并读取当前草稿。');if(file.size>limits.maxFileBytes)throw new Error(`单文件不能超过 ${limits.maxFileBytes} 字节`);const folder=active?.path.includes('/')?active.path.slice(0,active.path.lastIndexOf('/')+1):'examples/';const next={path:folder+file.name,contentBase64:bytesToBase64(new Uint8Array(await file.arrayBuffer()))};if(!upload.current)return;if(!validFilePath(next.path))throw new Error('上传文件路径无效');const existing=draft.files.find(f=>f.path===next.path);if(existing){setConflict(next);setRenameUpload(next.path);return;}if(draft.files.length>=limits.maxFiles)throw new Error(`最多 ${limits.maxFiles} 个文件`);if(filePathConflict(next.path,draft.files))throw new Error('文件路径与现有目录冲突');if(draft.files.reduce((n,f)=>n+fileBytes(f).length,0)+file.size>limits.maxTotalBytes)throw new Error(`完整包不能超过 ${limits.maxTotalBytes} 字节`);onChange({...draft,files:[...draft.files,next]});setPath(next.path);setPreview(false);}catch(cause){setLocalError(errorText(cause));}finally{if(upload.current)upload.current.value='';}};
 const applyUpload=(action:'replace'|'rename')=>{if(!conflict||!limits)return;const candidate=action==='rename'?{...conflict,path:renameUpload}:conflict;if(!validFilePath(candidate.path)||(action==='rename'&&filePathConflict(candidate.path,draft.files))){setLocalError('请填写不冲突的合法路径');return;}const files=action==='replace'?draft.files.map(f=>f.path===candidate.path?candidate:f):[...draft.files,candidate];if(files.length>limits.maxFiles){setLocalError(`最多 ${limits.maxFiles} 个文件`);return;}if(files.reduce((n,f)=>n+fileBytes(f).length,0)>limits.maxTotalBytes){setLocalError('文件总大小超过限制');return;}onChange({...draft,files});setPath(candidate.path);setConflict(null);setLocalError('');};
 const binaryHref=active&&content===null?`data:${/\.png$/i.test(active.path)?'image/png':/\.jpe?g$/i.test(active.path)?'image/jpeg':/\.webp$/i.test(active.path)?'image/webp':'application/octet-stream'};base64,${active.contentBase64}`:'';
 const stateLabel=busy?busyLabel+'…':historical?`历史版本 v${historical}`:dirty?'未保存':message?message:
  status==='published'?`已发布 · v${publishedVersion}`:status==='modified'?'有未发布修改':'已保存草稿';
 return <section className="rw-workspace rw-skill-detail" aria-label="Skill 文件工作区">
 <header className="rw-workspace-header">
  <div className="rw-skill-identity">
   <Button variant="ghost" onClick={onBack}><ArrowLeft/>返回</Button>
   <span className="studio-resource-icon"><FileText aria-hidden="true"/></span>
   {readOnly||(!renaming&&status) ? <>
    <h1><NameText name={draft.name||'新建 Skill'}/></h1>
    {canEdit&&!historical&&<Tooltip content="修改 Skill 名称">
     <Button className="rw-title-pencil" variant="ghost" size="icon" aria-label="修改 Skill 名称"
      disabled={busy||unknown} onClick={()=>{setRenaming(true);if(readOnly)onEdit();}}><Pencil/></Button>
    </Tooltip>}
   </> : <Input className="rw-title-input" aria-label="Skill 名称" placeholder="Skill 名称"
     required maxLength={120} value={draft.name} disabled={locked} autoFocus
     onChange={e=>onChange({...draft,name:e.target.value})}
     onFocus={e=>{previousTitle.current=draft.name;e.currentTarget.select();}}
     onBlur={e=>{if(e.currentTarget.value.trim())setRenaming(false);}}
     onKeyDown={e=>{
      if(e.nativeEvent.isComposing)return;
      if(e.key==='Escape'){onChange({...draft,name:previousTitle.current});e.currentTarget.blur();}
      if(e.key==='Enter')e.currentTarget.blur();
     }}/>}
   <span className="rw-status" role="status" data-status={historical?'history':dirty?'modified':status}>{stateLabel}</span>
  </div>
  <div className="rw-skill-tools">
   {canEdit&&<div className="rw-skill-actions">
    {historical
     ? <Button disabled={busy||unknown} onClick={onEdit}>基于此版本编辑</Button>
     : <>
       <Button className="rw-skill-edit" disabled={busy||unknown} onClick={readOnly?onEdit:onCancelEdit}>
        {readOnly?'编辑':'取消'}
       </Button>
       <Button variant="default" className="rw-skill-save" disabled={readOnly||busy||(!dirty&&!unknown)}
        aria-busy={busy&&busyLabel==='保存草稿'} onClick={onSave}>{unknown&&!readOnly?'核对原保存':'保存'}</Button>
       <Button variant="default" disabled={!canPublish||busy||unknown} onClick={onPublish}>发布</Button>
      </>}
   </div>}
   <Tooltip content="导出 ZIP"><Button className="rw-skill-tool" aria-label="导出 ZIP" disabled={busy||unknown||dirty} onClick={onExport}><Download/><span>导出 ZIP</span></Button></Tooltip>
   <Tooltip content="版本记录"><Button className="rw-skill-tool" aria-label="版本记录" onClick={onVersions}><History/><span>版本记录</span></Button></Tooltip>
  </div>
 </header>
 {(error||localError)&&<p className="rw-feedback" role="alert">{error||localError}</p>}
 <div className="rw-split">
 <aside className="rw-file-sidebar rw-split-left"><header><strong><FolderTree/> 文件 <small>{draft.files.length} 个</small></strong><div className="rw-inline-actions"><Tooltip content="新建文件"><Button variant="ghost" size="icon" aria-label="新建 Skill 文件" disabled={locked} onClick={()=>{setFileAction('new');setTarget('');setLocalError('');}}><Plus/></Button></Tooltip><Tooltip content="上传示例文件"><Button variant="ghost" size="icon" aria-label="上传 Skill 文件" disabled={locked||!limits} onClick={()=>upload.current?.click()}><Upload/></Button></Tooltip><Button variant="ghost" disabled={locked||dirty||!limits} onClick={()=>archive.current?.click()}>导入包</Button></div><input hidden type="file" ref={upload} onChange={e=>void addUpload(e.target.files?.[0])}/><input hidden type="file" ref={archive} accept=".json,.zip,application/json,application/zip" onChange={e=>{const file=e.target.files?.[0];e.target.value='';if(file)onImport(file);}}/></header><nav className="rw-file-list" aria-label="当前 Skill 文件">{draft.files.map(file=><button key={file.path} aria-current={file.path===active?.path} onClick={()=>{setPath(file.path);setPreview(false);}} style={{paddingLeft:8+Math.min(file.path.split('/').length-1,5)*12}}>{file.path.endsWith('.py')?<FileCode2/>:<FileText/>}<span>{file.path}</span></button>)}</nav><SkillLimits limits={limits}/>
 </aside>
 <main className="rw-editor-main rw-split-right">
  <div className="rw-skill-summary">
   <Field label="摘要">
    <Textarea aria-label="摘要" rows={1} maxLength={500} value={draft.description}
     readOnly={!canEdit||!!historical} disabled={busy||unknown}
     placeholder={canEdit&&!historical?'输入 Skill 的用途和适用场景':'暂无摘要'}
     onChange={e=>onSummaryChange(e.target.value)}/>
   </Field>
  </div>
  <div className="rw-file-pane">
   <header className="rw-file-header"><strong>{active?.path??'尚无文件'}</strong><span className="rw-spacer"/>{active?.path.endsWith('.md')&&<div className="rw-segmented"><Button variant="ghost" aria-pressed={!preview} onClick={()=>setPreview(false)}>源码</Button><Button variant="ghost" aria-pressed={preview} onClick={()=>setPreview(true)}>预览</Button></div>}{active&&<Popover><PopoverTrigger asChild><Button variant="ghost" size="icon" aria-label="文件操作"><MoreHorizontal/></Button></PopoverTrigger><PopoverContent><div className="rw-inline-actions"><Button disabled={locked} onClick={()=>{setFileAction('rename');setTarget(active.path);setLocalError('');}}>重命名</Button><Button disabled={locked} onClick={()=>{setFileAction('delete');setLocalError('');}}>删除</Button><Button onClick={()=>downloadSkillFile(active)}><Download/>下载</Button></div></PopoverContent></Popover>}</header>{active?content!==null?preview?<div className="rw-markdown"><MarkdownMessage text={content}/></div>:<Suspense fallback={<div className="rw-state" role="status">正在加载编辑器…</div>}><CodeEditor resetHistoryOnReplace path={active.path} value={content} readOnly={locked} onChange={changeFile} onSave={locked||!dirty?undefined:onSave}/></Suspense>:<div className="rw-binary"><strong>{active.path}</strong><span className="rw-muted">二进制文件 · {fileBytes(active).length} 字节</span>{/\.(png|jpe?g|webp)$/i.test(active.path)&&<img src={binaryHref} alt={active.path}/>}<Button onClick={()=>downloadSkillFile(active)}><Download/>下载文件</Button></div>:<div className="rw-state">新建文件或上传示例文件</div>}<footer className="rw-code-footer">{content!==null?`${content.split('\n').length} 行 · UTF-8`:'二进制内容'}</footer>
   </div>
 </main>
 </div>
 <Dialog open={fileAction!==null} onOpenChange={open=>{if(!open)setFileAction(null);}}><DialogContent className="rw-modal"><DialogTitle>{fileAction==='delete'?'删除文件':fileAction==='rename'?'重命名文件':'新建文件'}</DialogTitle><DialogDescription>{fileAction==='delete'?`将从当前草稿移除 ${active?.path}，历史版本不变。${active?.path==='SKILL.md'?'发布前需补齐 SKILL.md。':''}`:'目录由相对路径自动生成。'}</DialogDescription>{fileAction!=='delete'&&<Input aria-label="Skill 文件路径" value={target} onChange={e=>setTarget(e.target.value)} placeholder="examples/input.json"/>}{localError&&<p role="alert">{localError}</p>}<div className="rw-modal-actions"><Button onClick={()=>setFileAction(null)}>取消</Button><Button variant="default" onClick={fileOperation}>确认</Button></div></DialogContent></Dialog>
 <Dialog open={Boolean(conflict)} onOpenChange={open=>{if(!open)setConflict(null);}}><DialogContent className="rw-modal"><DialogTitle>文件已存在</DialogTitle><DialogDescription>选择替换、另存路径或跳过。不会静默覆盖当前文件。</DialogDescription><p>{conflict?.path}</p><Input aria-label="上传文件新路径" value={renameUpload} onChange={e=>setRenameUpload(e.target.value)}/>{localError&&<p role="alert">{localError}</p>}<div className="rw-modal-actions"><Button onClick={()=>setConflict(null)}>跳过</Button><Button onClick={()=>applyUpload('rename')}>重命名添加</Button><Button variant="default" onClick={()=>applyUpload('replace')}>替换</Button></div></DialogContent></Dialog>
 </section>;
}
