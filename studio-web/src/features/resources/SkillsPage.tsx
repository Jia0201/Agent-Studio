import {useEffect,useRef,useState} from 'react';
import {useQuery,useQueryClient} from '@tanstack/react-query';
import {CircleCheck} from 'lucide-react';
import type {SkillDocument,SkillFile,SkillFormatCandidate,SkillImportDecision,SkillImportPreview,SkillImportSource,SkillValidation,SkillPublication,SkillWorkspaceDetail} from '@agent-studio/contracts/skill-workspace';
import {Button,Dialog,DialogContent,DialogDescription,DialogTitle,Input,Select} from '@/shared/ui';
import {skillErrorText as errorText} from './lib/skillExecution';
import {ApiError,downloadJson,formatDate} from '@/shared/api/client';
import {clientUuid} from '@/shared/lib/uuid';
import {useEditorGuard} from '@/features/studio/useNavigationGuard';
import {commitStudioLocation,studioHref} from '@/router';
import {skillsQuery} from './api/directoryQueries';
import {SkillDirectory} from './SkillDirectory';
import './styles/resources.css';
import {SkillFileWorkspace} from './SkillFileWorkspace';
import {useResourceLocation} from './lib/useResourceLocation';
import {bytesToBase64,draftDocument,emptySkill,textFile} from './lib/skillFiles';
import * as service from './api/skillApi';
type Pending={key:string;lookup?:(key:string)=>Promise<unknown>;run:(key:string)=>Promise<unknown>;after:(result:unknown)=>Promise<void>;label?:string};
function uncertain(cause:unknown){return !(cause instanceof ApiError)||cause.status>=500||cause.status===408||/UNKNOWN|UNCERTAIN/.test(cause.code??'');}
export function SkillsPage(){
 const busyRef=useRef(false),[busyLabel,setBusyLabel]=useState('');
 const route=useResourceLocation(),client=useQueryClient(),isNew=route.id==='new';
 const [search,setSearch]=useState(route.search);useEffect(()=>setSearch(route.search),[route.search]);useEffect(()=>{if(search===route.search)return;const timer=setTimeout(()=>route.change({search,page:null},true),300);return()=>clearTimeout(timer);},[search,route.search]);
 const list=useQuery({...skillsQuery(client,route.search,route.page,route.pageSize),enabled:!route.id});
 const detail=useQuery({queryKey:['skill-workspace',route.id],queryFn:({signal})=>service.getSkill(route.id,signal),enabled:!!route.id&&!isNew,retry:false});
 const [draft,setDraft]=useState<SkillDocument|null>(null),[sourceId,setSourceId]=useState(''),[editing,setEditing]=useState(false),[busy,setBusy]=useState(false),[unknown,setUnknown]=useState(false),[error,setError]=useState(''),[message,setMessage]=useState(''),[validation,setValidation]=useState<SkillValidation|null>(null),[format,setFormat]=useState<SkillFormatCandidate|null>(null),[undo,setUndo]=useState<{path:string;file:SkillFile;after:string}|null>(null);
 const [versionOpen,setVersionOpen]=useState(false),[historical,setHistorical]=useState<service.HistoricalSkill|null>(null),[importData,setImportData]=useState<{source:SkillImportSource;preview:SkillImportPreview}|null>(null),[choices,setChoices]=useState<Record<string,SkillImportDecision>>({});const pending=useRef<Pending|null>(null),keepAfterCreate=useRef(''),importInput=useRef<HTMLInputElement>(null);const [newImport,setNewImport]=useState<{file:File;name:string}|null>(null);
 const [editorReset,setEditorReset]=useState(0);
 const [publication,setPublication]=useState<{target:SkillWorkspaceDetail;version?:string}|null>(null);
 const dirty=!!draft&&(isNew||!!detail.data&&JSON.stringify(draftDocument(draft))!==JSON.stringify(draftDocument(detail.data))),dirtyRef=useRef(dirty);dirtyRef.current=dirty;
 const setWorking=(value:boolean)=>{busyRef.current=value;setBusy(value);};
 const {guard,requestLeave}=useEditorGuard(dirty||unknown||!!newImport);
 useEffect(()=>{setPublication(null);if(route.id&&keepAfterCreate.current===route.id){keepAfterCreate.current='';return;}setSourceId('');setDraft(null);setHistorical(null);setError('');setMessage('');setValidation(null);setFormat(null);setUndo(null);setUnknown(false);pending.current=null;if(isNew){setDraft(emptySkill());setSourceId('new');setEditing(true);}else setEditing(false);},[route.id]);
 useEffect(()=>{if(detail.data&&(sourceId!==route.id||!dirtyRef.current)){setDraft(draftDocument(detail.data));setSourceId(route.id);}},[detail.data,route.id]);
 const history=useQuery({queryKey:['skill-history',route.id],queryFn:()=>service.skillHistory(route.id),enabled:versionOpen&&!!route.id&&!isNew,retry:false});
 const refresh=async(id=route.id)=>{const next=await client.fetchQuery({queryKey:['skill-workspace',id],queryFn:()=>service.getSkill(id),staleTime:0});setDraft(draftDocument(next));setSourceId(id);await client.invalidateQueries({queryKey:['skill-workspaces']});return next;};
 const execute=async(task:Pending)=>{
  if(busyRef.current)return;
  const lookup=unknown&&pending.current===task?task.lookup:undefined;
  pending.current=task;
  setBusyLabel(task.label??'保存草稿');
  setWorking(true);setError('');setMessage('');
  try{
   let result:unknown;
   try{
    result=await (lookup??task.run)(task.key);
   }catch(cause){
    if(pending.current!==task)return;
    const unconfirmed=!!lookup||uncertain(cause);
    setError(unconfirmed&&task.lookup?'发布结果尚未确认，请核对原发布。':errorText(cause));
    setUnknown(unconfirmed);
    if(!unconfirmed)pending.current=null;
    return;
   }
   if(pending.current!==task)return;
   setUnknown(false);pending.current=null;
   await task.after(result);
  }catch(cause){
   setError('操作已完成，但重新读取失败：'+errorText(cause));
  }finally{setWorking(false);}
 };
 const save=()=>{if(unknown&&pending.current){void execute(pending.current);return;}if(!isNew&&!detail.data){setError('请先重新读取当前草稿修订再保存');void detail.refetch();return;}if(!draft||!draft.name.trim()){setError('请填写 Skill 名称');return;}const body=draftDocument({...draft,name:draft.name.trim()}),id=isNew?'':route.id,revision=detail.data?.draftRevision??'0';void execute({key:clientUuid(),run:key=>service.saveSkill(id,body,revision,key,detail.data?.basePublishedRevision),after:async(result)=>{const saved=result as {id:string};if(!id){setSourceId(saved.id);keepAfterCreate.current=saved.id;route.change({resource:saved.id,kind:null},true);}await refresh(saved.id);setEditing(true);setMessage('草稿已保存');setValidation(null);setUndo(null);}});};
 const check=async()=>{if(!detail.data||dirty||busyRef.current)return;setBusyLabel('校验文件');setWorking(true);setError('');setValidation(null);try{const result=await service.validateSkill(route.id,detail.data.contentDigest);
 if(result.contentDigest!==detail.data.contentDigest)throw new Error('校验内容已变化，请重新校验。');
 setValidation(result);}catch(cause){setError(errorText(cause));}finally{setWorking(false);}};
 const formatFile=async(path:string)=>{if(!detail.data||dirty||busyRef.current)return;setBusyLabel('生成格式化差异');setWorking(true);setError('');try{setFormat(await service.formatSkill(route.id,detail.data.contentDigest,path));}catch(cause){setError(errorText(cause));}finally{setWorking(false);}};
 const importFile=async(input:File)=>{if(!detail.data||dirty||busyRef.current)return;setBusyLabel('解析导入包');setError('');if(input.size>detail.data.limits.maxImportBytes){setError(`导入包最多 ${detail.data.limits.maxImportBytes} 字节`);return;}setWorking(true);try{const source:SkillImportSource={format:/\.zip$/i.test(input.name)?'zip':'json',contentBase64:bytesToBase64(new Uint8Array(await input.arrayBuffer()))};const preview=await service.previewImport(route.id,source);setImportData({source,preview});setChoices({});}catch(cause){setError(errorText(cause));}finally{setWorking(false);}};
 const createFromImport=async()=>{if(!newImport||busyRef.current)return;if(unknown&&pending.current){void execute(pending.current);return;}if(!newImport.name.trim()){setError('请填写 Skill 名称');return;}if(!list.data?.limits){setError('文件限制尚未读取');return;}if(newImport.file.size>list.data.limits.maxImportBytes){setError(`导入包最多 ${list.data.limits.maxImportBytes} 字节`);return;}let source:SkillImportSource;try{source={format:/\.zip$/i.test(newImport.file.name)?'zip':'json',contentBase64:bytesToBase64(new Uint8Array(await newImport.file.arrayBuffer()))};}catch(cause){setError(errorText(cause));return;}const body={...emptySkill(),name:newImport.name.trim()};void execute({key:clientUuid(),run:key=>service.saveSkill('',body,'0',key),after:async(result)=>{const id=(result as {id:string}).id;setSourceId(id);keepAfterCreate.current=id;route.change({resource:id},true);setNewImport(null);await refresh(id);setEditing(true);try{setImportData({source,preview:await service.previewImport(id,source)});setChoices({});}catch(cause){setError('草稿已创建，导入解析未通过：'+errorText(cause));}}});};
 const importApply=()=>{if(!importData||!detail.data)return;const body={...importData.source,expectedRevision:detail.data.draftRevision,previewDigest:importData.preview.previewDigest,...(detail.data.draftRevision==='0'?{basePublishedRevision:detail.data.basePublishedRevision}:{}),decisions:Object.values(choices)};void execute({label:'导入文件',key:clientUuid(),run:key=>service.applyImport(route.id,body,key),after:async()=>{await refresh();setImportData(null);setEditing(true);setValidation(null);setMessage('文件已导入当前草稿，尚未发布');}});};
 const backToSkills=()=>route.change({resource:null,kind:null});
 const cancelEdit=()=>{
  if(busyRef.current||unknown)return;
  if(isNew){backToSkills();return;}
  if(!detail.data)return;
  const saved=detail.data;
  requestLeave(()=>{
   setDraft(draftDocument(saved));setEditing(false);setEditorReset(value=>value+1);
   setFormat(null);setUndo(null);setValidation(null);setMessage('');setError('');
  });
 };
 const canEdit=isNew||detail.data?.canEdit===true;
 const canPublish=!!detail.data&&canEdit&&!historical&&!isNew&&!dirty&&!detail.isError&&
  detail.data.draftRevision!=='0'&&(detail.data.status==='draft'||detail.data.status==='modified');
 const publish=()=>{
  if(unknown&&pending.current?.lookup){void execute(pending.current);return;}
  if(!publication||publication.version||!canPublish||busyRef.current)return;
  const {id,draftRevision,contentDigest}=publication.target;
  if(id!==route.id||detail.data?.draftRevision!==draftRevision||detail.data.contentDigest!==contentDigest){
   setError('草稿已更新，请取消后重新核对再发布。');
   return;
  }
  const verify=(receipt:SkillPublication)=>{
   const revision=(v:string)=>typeof v==='string'&&/^[1-9][0-9]{0,17}$/.test(v);
   if(receipt?.id!==id||receipt.status!=='published'||receipt.contentDigest!==contentDigest||
    !revision(receipt.version)||!revision(receipt.draftRevision)||!receipt.versionId||
    receipt.draftRevision===draftRevision||receipt.version===publication.target.publishedRevision)
    throw new Error('发布回执不匹配');
   return receipt;
  };
  void execute({
   label:'发布版本',key:clientUuid(),
   run:key=>service.publishSkill(id,draftRevision,contentDigest,key).then(verify),
   lookup:key=>service.workspaceResult<SkillPublication>(key,'publish',id).then(verify),
   after:async result=>{
    const receipt=result as SkillPublication;
    // The server advances both revisions without changing the saved document.
    // Use the confirmed revision even if the next detail read is unavailable.
    void client.cancelQueries({queryKey:['skill-workspace',id]});
    client.setQueryData<SkillWorkspaceDetail>(['skill-workspace',id],current=>
     current?.draftRevision===draftRevision&&current.contentDigest===contentDigest
      ? {...current,status:'published',draftRevision:receipt.draftRevision,
         publishedRevision:receipt.version,basePublishedRevision:receipt.version}
      : current);
    setPublication({target:publication.target,version:receipt.version});
    setEditing(false);setValidation(null);setUndo(null);
    void client.invalidateQueries({queryKey:['skill-workspaces']});
    void client.invalidateQueries({queryKey:['skill-history',id]});
    void client.invalidateQueries({queryKey:['agent-resources']});
   },
  });
 };
 const exportCurrent=async()=>{if(isNew||busyRef.current)return;setBusyLabel('导出文件包');setWorking(true);setError('');try{downloadJson(`${shown?.name||'skill'}.json`,await service.exportSkill(route.id,historical?.version));}catch(cause){setError(errorText(cause));}finally{setWorking(false);}};
 const openHistory=async(revision:string)=>{if(busyRef.current)return;setBusyLabel('读取历史版本');if(dirty){setError('请先保存或放弃当前修改，再查看历史版本');return;}setWorking(true);setError('');try{setHistorical(await service.skillVersion(route.id,revision));setVersionOpen(false);}catch(cause){setError(errorText(cause));}finally{setWorking(false);}};
 const shown=historical??draft,limits=detail.data?.limits??list.data?.limits,readOnly=!!historical||!editing||!canEdit;
 const release=historical?.version??detail.data?.publishedRevision;
 const evaluate=release&&/^[1-9][0-9]*$/.test(release)&&!isNew
   ? ()=>commitStudioLocation(studioHref('evaluations',{mode:'skills',skillId:route.id,skillVersion:release})) : undefined;
 return <div className="rw-workspace">
 <div hidden={!!route.id} style={{height:'100%',minHeight:0}}>
  <SkillDirectory route={route} list={list} search={search} onSearch={setSearch}
    onBuild={()=>commitStudioLocation(studioHref('skill-builder'))} onImport={()=>importInput.current?.click()}/>
 </div>
 {route.id&&(shown&&(isNew||sourceId===route.id)?<SkillFileWorkspace
  key={editorReset} canEdit={canEdit} status={detail.data?.status}
  onCancelEdit={cancelEdit} evaluationVersion={release} onEvaluate={evaluate} draft={shown} onChange={value=>{if(!readOnly&&!busy&&!unknown){setDraft(value);setMessage('');setError('');}}} onBack={()=>{if(historical)setHistorical(null);else backToSkills();}} onEdit={()=>{setError('');if(historical){setDraft(draftDocument(historical));setHistorical(null);}setEditing(true);}} onSave={save} onPublish={()=>{
   if(canPublish&&detail.data&&!busy&&!unknown){
    setError('');setMessage('');setPublication({target:detail.data});
   }
  }} onValidate={()=>void check()} onFormat={path=>void formatFile(path)} onImport={input=>void importFile(input)} onVersions={()=>setVersionOpen(true)} onExport={()=>void exportCurrent()} limits={limits} readOnly={readOnly} historical={historical?.version} dirty={dirty} busy={busy} busyLabel={busyLabel} unknown={unknown} error={error} message={busy?busyLabel+'…':message} validation={!historical&&validation?.contentDigest===detail.data?.contentDigest?validation:null} format={format} onApplyFormat={()=>{if(format&&draft&&format.contentDigest===detail.data?.contentDigest&&!dirty){const before=draft.files.find(f=>f.path===format.path),after=textFile(format.path,format.after);if(!before)return;setUndo({path:format.path,file:before,after:after.contentBase64});setDraft({...draft,files:draft.files.map(f=>f.path===format.path?after:f)});setFormat(null);setMessage('格式化已应用，尚未保存；可撤销。');}}} onCloseFormat={()=>setFormat(null)} formatAvailable={detail.data?.capabilities.staticPython==='configured'} canPublish={canPublish}
 reason={detail.data?.capabilities.runtimeAttachments===false&&(draft?.files.length??0)>1?'附件可保存归档，运行时附件访问尚未开放':undefined}/>:<div className="rw-state" role={detail.error?'alert':'status'}>{detail.error?errorText(detail.error):'正在读取 Skill…'}{detail.error&&<Button onClick={()=>void detail.refetch()}>重新读取</Button>}<Button onClick={()=>route.change({resource:null,kind:null})}>返回 Skills</Button></div>)}
 {route.id&&!isNew&&detail.isError&&<div className="rw-feedback" role="alert">{errorText(detail.error)}<Button onClick={()=>void detail.refetch()}>重新读取配置</Button></div>}{undo&&dirty&&<div className="rw-feedback"><Button variant="ghost" disabled={busy||unknown||draft?.files.find(file=>file.path===undo.path)?.contentBase64!==undo.after} onClick={()=>{setDraft(current=>current?{...current,files:current.files.map(file=>file.path===undo.path?undo.file:file)}:current);setUndo(null);setMessage('已撤销格式化');}}>撤销格式化</Button></div>}
 <input hidden ref={importInput} type="file" accept=".json,.zip,application/json,application/zip" onChange={e=>{const chosen=e.target.files?.[0];e.target.value='';if(chosen){setError('');setNewImport({file:chosen,name:chosen.name.replace(/\.(json|zip)$/i,'')});}}}/><Dialog open={!!newImport} onOpenChange={open=>{if(!open&&!busy&&!unknown)setNewImport(null);}}><DialogContent className="rw-modal"><DialogTitle>导入 Skill</DialogTitle><DialogDescription>创建新草稿后预览包内文件与校验问题，不自动发布。导入到已有 Skill 请从其详情页操作。</DialogDescription><p>{newImport?.file.name}</p><Input aria-label="导入 Skill 名称" disabled={busy||unknown} value={newImport?.name??''} onChange={e=>setNewImport(value=>value?{...value,name:e.target.value}:value)}/>{error&&<p role="alert">{error}</p>}<div className="rw-modal-actions"><Button disabled={busy||unknown} onClick={()=>setNewImport(null)}>取消</Button><Button disabled={busy} variant="default" onClick={()=>void createFromImport()}>{unknown?'核对原创建':'创建草稿并预览导入'}</Button></div></DialogContent></Dialog><Dialog open={versionOpen} onOpenChange={setVersionOpen}><DialogContent className="rw-modal"><DialogTitle>版本记录</DialogTitle><DialogDescription>历史发布版本只读，不修改已有 Agent 的固定绑定。</DialogDescription>{isNew?<p>此 Skill 尚未保存</p>:history.isPending?<p role="status">正在读取版本…</p>:history.error?<p role="alert">{errorText(history.error)}</p>:history.data?.items.length?<ul className="rw-versions">{history.data.items.map(v=><li key={v.versionId}><strong>v{v.version}</strong><span>{formatDate(v.createdAt)}</span><span className="rw-spacer"/><Button disabled={busy||dirty||unknown} onClick={()=>void openHistory(String(v.version))}>查看</Button></li>)}</ul>:<p>尚无已发布版本</p>}<div className="rw-modal-actions"><Button onClick={()=>setVersionOpen(false)}>关闭</Button></div></DialogContent></Dialog>
 <Dialog open={publication?.target.id===route.id} onOpenChange={open=>{if(!open&&!busy&&!unknown)setPublication(null);}}>
  <DialogContent className="rw-modal rw-skill-publish">
   {publication?.version?<>
    <DialogTitle aria-live="polite"><CircleCheck aria-hidden="true"/>发布成功</DialogTitle>
    <DialogDescription>「{publication.target.name}」已发布为 v{publication.version}。<br/>已有 Agent 仍使用原版本。</DialogDescription>
    <div className="rw-modal-actions">
     <Button onClick={()=>{setPublication(null);setEditing(true);}}>继续编辑</Button>
     <Button variant="default" onClick={()=>{setPublication(null);backToSkills();}}>返回 Skills 首页</Button>
    </div>
   </>:<>
    <DialogTitle>发布 Skill 新版本</DialogTitle>
    <DialogDescription>将重新校验「{publication?.target.name}」已保存的文件。已有 Agent 仍使用原版本。</DialogDescription>
    {error&&<p role="alert">{error}</p>}
    <div className="rw-modal-actions">
     <Button disabled={busy||unknown} onClick={()=>setPublication(null)}>取消</Button>
     <Button variant="default" loading={busy} loadingLabel={unknown?'核对中…':'发布中…'}
      disabled={busy||(!unknown&&!canPublish)} onClick={publish}>{unknown?'核对原发布':'确认发布'}</Button>
    </div>
   </>}
  </DialogContent>
 </Dialog>
 <Dialog open={!!importData} onOpenChange={open=>{if(!busy&&!unknown&&!open)setImportData(null);}}><DialogContent className="rw-modal"><DialogTitle>导入到当前 Skill 草稿</DialogTitle><DialogDescription>确认目录和冲突处理后应用；不导入包内的身份、权限或发布状态。</DialogDescription><div className="rw-import-files">{importData?.preview.files.map(f=><div className="rw-import-file" key={f.path}><span>{f.path}<small> · {f.size} 字节</small></span>{importData.preview.conflicts.includes(f.path)?<><Select aria-label={`${f.path} 冲突处理`} value={choices[f.path]?.action??''} onValueChange={action=>setChoices(prev=>({...prev,[f.path]:{path:f.path,action:action as SkillImportDecision['action'],...(action==='rename'?{targetPath:''}:{})}}))}><option value="">选择处理方式</option><option value="replace">替换</option><option value="rename">重命名</option><option value="skip">跳过</option></Select>{choices[f.path]?.action==='rename'&&<Input aria-label={`${f.path} 新路径`} value={choices[f.path].targetPath??''} onChange={e=>setChoices(prev=>({...prev,[f.path]:{...prev[f.path],targetPath:e.target.value}}))}/>}</>:<span className="rw-muted">新增</span>}</div>)}</div>{importData?.preview.validation.issues.map((issue,i)=><p className="rw-muted" key={i}>{issue.path}:{issue.line} · {issue.message}</p>)}{error&&<p role="alert">{error}</p>}<div className="rw-modal-actions"><Button disabled={busy||unknown} onClick={()=>setImportData(null)}>取消</Button><Button variant="default" disabled={busy||!importData||importData.preview.conflicts.some(path=>!choices[path]||choices[path].action==='rename'&&!choices[path].targetPath)} onClick={()=>unknown?save():importApply()}>{unknown?'核对原导入':'应用到草稿'}</Button></div></DialogContent></Dialog>{guard}
 </div>;
}
