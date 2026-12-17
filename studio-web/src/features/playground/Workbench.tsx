import { useEffect, useLayoutEffect, useRef, useState, type FormEvent, type ReactNode } from 'react';
import { ArrowUp, Cpu, Image as ImageIcon, Mic, Paperclip, Plus, Save, SlidersHorizontal, Sparkles, Square, TextQuote, Video, Volume2, X } from 'lucide-react';
import { Button, Dialog, DialogContent, DialogTitle, DialogDescription, ErrorMessage, Field, Input, Textarea, Tooltip } from '@/shared/ui';
import { isActive, operationLabels, parametersSchema, type ArtifactView, type ParameterSettings, type Parameters, type RunView, type Submit, type Operation } from '@agent-studio/contracts/legacy/index';
import { api, errorText, post, type Credential, type Deployment, type Provider } from '@/shared/api/client';
import type { Route } from '@/router';
import { WorkbenchTopbar } from '@/layout/WorkbenchTopbar';
import { ChatTopbar } from './ChatTopbar';
import { DecisionWorkbench } from './DecisionWorkbench';
import { ModelPicker as ModelPickerControl, type ModelOption } from './ModelPicker';
import { FloatingComposer } from './FloatingComposer';
import { DebugPanel } from './DebugPanel';
import { PromptTemplatePickerDialog } from '@/features/prompts/PromptTemplatePickerDialog';
import { ENABLE_VECTOR, isVectorOperation } from '@/shared/config/features';
import { DualConversation } from './DualConversation';
import { clientUuid } from '@/shared/lib/uuid';
import {SubmissionFeedback,submissionMayHaveBeenAccepted,type LocalSubmission} from '@/shared/ui/SubmissionFeedback';
import {useNavigationGuard} from '@/features/studio/useNavigationGuard';
import { PROMPT_SCENE_OPERATION, type PromptOperation } from '@/shared/lib/promptTypes';
import { ParameterFields } from './components/ParameterFields';
import { AssetResults } from './components/AssetResults';
import { RunResult } from './components/RunResult';
import './components/media-studio.css';

export { AssetResults, ParameterFields };

type Side = 'A' | 'B';
type Props = { modalities?:ReactNode; route: Route; visible: boolean; isAdmin: boolean; sidebarOpen:boolean; onOpenSidebar:()=>void; environment:string; role:string; mockEnabled:boolean; deployments: Deployment[]; credentials?: Credential[]; providers?: Provider[]; runs: RunView[]; upsert: (runs: RunView[]) => void; reconnecting: string[]; notify: (message: string) => void; restore?: { conversationId: string; runs: RunView[]; nonce: number }; replay?: { snapshot: Submit; nonce: number }; inspect?: { run: RunView; attemptId?: string; nonce: number }; onConfigure: () => void };
const routeOperation = (route: Route): Operation => route === 'image' ? 'image' : route === 'audio' ? 'tts' : route === 'video' ? 'video' : route === 'decision' ? 'decision' : route === 'vector' ? 'embedding' : 'chat';
const IMAGE_RATIOS: { value: string; label: string; frame: string }[] = [
  { value: '', label: '默认', frame: 'auto' },
  { value: '1024x1024', label: '1:1 方形', frame: 'square' },
  { value: '1280x720', label: '16:9 横屏', frame: 'landscape' },
  { value: '720x1280', label: '9:16 竖屏', frame: 'portrait' },
  { value: '1536x1024', label: '3:2 横版', frame: 'wide' },
  { value: '1024x1536', label: '2:3 竖版', frame: 'tall' },
];
const MEDIA_INSPIRATIONS: Record<'image' | 'image-edit' | 'video' | 'tts', { label: string; prompt: string }[]> = {
  image: [
    { label: '极简产品摄影', prompt: '一款磨砂白智能音箱放在浅灰水泥台面上，清晨柔和侧光，极简工业设计，商业静物摄影，8K 高清细节' },
    { label: '国风山水插画', prompt: '云雾缭绕的青绿山水画卷，远山如黛，一叶扁舟停泊湖面，细腻水彩质感，留白构图' },
    { label: '赛博雨夜街景', prompt: '雨后的未来都市霓虹街道，地面倒映着蓝紫色霓虹招牌，电影级宽画幅光影，写实风格' },
  ],
  'image-edit': [
    { label: '更换背景光线', prompt: '保留画面主体不变，将背景替换为温暖的日落海滩，自然柔和的黄金时刻光照' },
    { label: '水彩插画风', prompt: '保持原图构图与人物特征，整体转换为通透清新的手绘水彩插画风格' },
  ],
  video: [
    { label: '航拍海边日落', prompt: '无人机缓慢向前航拍，金色夕阳洒在平静海面上，海浪轻拍礁石，电影级暖色调，稳定流畅运镜' },
    { label: '咖啡拉花特写', prompt: '微距特写镜头，热牛奶缓缓倒入浓缩咖啡形成精致树叶拉花，浅景深，温暖咖啡馆氛围灯' },
  ],
  tts: [
    { label: '产品播报开场', prompt: '欢迎来到 Agent Studio 模型广场。在这里，你可以快速体验语言、图像、视频、语音与结构化决策能力。' },
    { label: '温柔旁白', prompt: '夜色渐浓，窗外细雨轻敲玻璃，泡一杯热茶，让思绪在安静的时光里慢慢沉淀。' },
  ],
};
const promptOperationFor=(route:Route,operation:Operation):PromptOperation=>route==='text'?PROMPT_SCENE_OPERATION.vision:operation==='image-edit'?PROMPT_SCENE_OPERATION.image_edit:operation==='tts'?PROMPT_SCENE_OPERATION.speech:operation==='image'?PROMPT_SCENE_OPERATION.image:operation==='video'?PROMPT_SCENE_OPERATION.video:operation==='chat'?PROMPT_SCENE_OPERATION.language:PROMPT_SCENE_OPERATION.vision;

export function Workbench(props: Props) {
  const { route, deployments, credentials = [], providers = [], runs, upsert, notify } = props;
  const [templateTarget,setTemplateTarget]=useState<'input'|'A'|'B'|null>(null);
  const [templateUses,setTemplateUses]=useState<Record<string,{templateId:string;templateVersion:number;variables:Record<string,string>}>>({});
  const selection=useRef({start:0,end:0});
  const [operation, setOperation] = useState<Operation>(routeOperation(route));
  const [dual, setDual] = useState(false), [modelA, setModelA] = useState(''), [modelB, setModelB] = useState('');
  const [drafts, setDrafts] = useState<Record<string,string>>({}), [documents, setDocuments] = useState('');
  const [parameters, setParameters] = useState<Record<Side,Parameters>>({ A:{},B:{} });
  const [parameterSettings,setParameterSettings]=useState<Record<Side,ParameterSettings>>({A:{},B:{}});
  const [attachments, setAttachments] = useState<ArtifactView[]>([]), [assetSessionId,setAssetSessionId] = useState<string>();
  const [conversationId, setConversationId] = useState<string>(), [resultIds,setResultIds] = useState<string[]>([]);
  const [newConfirm,setNewConfirm]=useState(false);
  const [debugOpen,setDebugOpen] = useState(false), [debugSide,setDebugSide] = useState<Side>('A'), [debugRunId,setDebugRunId] = useState(''), [debugAttemptId,setDebugAttemptId] = useState(''), [debugTab,setDebugTab] = useState('参数');
  const submissionLock=useRef(false),viewEpoch=useRef(0);
  const [localSubmissions,setLocalSubmissions]=useState<(LocalSubmission&{route:Route})[]>([]);
  const visibleSubmissions=localSubmissions.filter(item=>item.route===route);
  const uncertainSubmission=visibleSubmissions.some(item=>item.phase==='unknown');
  const currentRoute=useRef(route);currentRoute.current=route;
  const submissionGuard=useNavigationGuard(uncertainSubmission,{title:"离开当前对话？",description:"提交结果仍未知。请先记录消息上的请求编号，并到模型记录核对；离开不会取消或重发原请求。",stayLabel:"留在对话",leaveLabel:"离开并保留原提交"});
  const [busy,setBusy] = useState(false), [uploading,setUploading] = useState(false), [error,setError] = useState('');
  const [lastSubmission,setLastSubmission] = useState<{ input:Submit; runIds:string[] }>(), [experimentName,setExperimentName] = useState(''), [saveOpen,setSaveOpen] = useState(false), [saveBusy,setSaveBusy] = useState(false);
  const [replaySnapshot,setReplaySnapshot] = useState<Submit>();
  const inputRef = useRef<HTMLTextAreaElement>(null), scrollRef = useRef<HTMLDivElement>(null), fileRef = useRef<HTMLInputElement>(null), debugTrigger = useRef<HTMLButtonElement>(null);
  const following = useRef(true), previousRoute = useRef(route);
  const isChat = route === 'chat';
  const draftKey = isChat ? 'conversation' : operation;
  const draft = drafts[draftKey] ?? '';
  const setDraft = (value:string) => setDrafts(previous => ({...previous,[draftKey]:value}));
  const isDeploymentReady = (deployment: Deployment) => deployment.available !== undefined ? deployment.available : credentials.length > 0 ? credentials.some(credential => credential.id === deployment.credentialId && credential.enabled && !credential.revoked) : true;
  const available = deployments.filter(deployment => deployment.config.capabilities.operations.includes(operation) && isDeploymentReady(deployment));
  const modelOptions:ModelOption[]=deployments.map(deployment=>{const supports=deployment.config.capabilities.operations.includes(operation);const ready=isDeploymentReady(deployment);return{id:deployment.id,name:deployment.name,model:deployment.config.model,provider:deployment.sourceName||providers.find(provider=>provider.id===deployment.providerId)?.name||'',disabled:!supports||!ready,reason:!supports?'不支持当前操作':!ready?'模型不可用':undefined};});
  const deploymentA = available.find(deployment => deployment.id === modelA) ?? available[0];
  const deploymentB = available.find(deployment => deployment.id === modelB) ?? available[1] ?? available[0];
  const isMedia = route === 'image' || route === 'audio' || route === 'video';
  const attachmentsAllowed = operation === 'chat' ? Boolean(deploymentA?.config.capabilities.vision && (!dual || deploymentB?.config.capabilities.vision)) : operation === 'asr' || operation === 'image-edit' || (operation === 'video' && Boolean(deploymentA?.config.capabilities.vision));
  const shownRuns = isChat ? runs.filter(run => run.conversationId && run.conversationId === conversationId) : runs.filter(run => resultIds.includes(run.id));
  const running = shownRuns.some(run => isActive(run.status));
  const selectedDeployment = debugSide === 'A' ? deploymentA : deploymentB;
  const debugCandidates = [...runs.filter(run => run.side === debugSide && (shownRuns.some(current => current.id === run.id) || run.id === debugRunId))].reverse();
  const selectedRun = debugRunId ? runs.find(run => run.id === debugRunId && run.side === debugSide) : undefined;
  const selectedAttempt = selectedRun?.attempts?.find(attempt => attempt.id === debugAttemptId) ?? selectedRun?.attempts?.at(-1);
  const groups = [...new Set(shownRuns.map(run => run.turnId))].map(id => shownRuns.filter(run => run.turnId === id));
  useEffect(() => { if (props.visible) { setOperation(routeOperation(route)); setError(''); if (previousRoute.current !== route) { viewEpoch.current++; setAttachments([]); setAssetSessionId(route === 'chat' ? conversationId : undefined); setReplaySnapshot(undefined); setResultIds([]); setLastSubmission(undefined); setParameters({A:{},B:{}}); setParameterSettings({A:{},B:{}}); setTemplateUses(previous=>{const next={...previous};delete next.systemA;delete next.systemB;return next;}); if (route === 'image' || route === 'audio' || route === 'video') setDual(false); previousRoute.current = route; } } }, [route, props.visible]);
  useEffect(() => { if (!props.restore) return; viewEpoch.current++;setLocalSubmissions(items=>items.filter(item=>item.route!==route)); setConversationId(props.restore.conversationId); const latestA = props.restore.runs.filter(run => run.side === 'A').at(-1), latestB = props.restore.runs.filter(run => run.side === 'B').at(-1); setModelA(latestA?.snapshot.deploymentId ?? ''); setModelB(latestB?.snapshot.deploymentId ?? ''); setDual(Boolean(latestB)); setAssetSessionId(latestA?.snapshot.assetSessionId); setAttachments([]); setParameters({A:{},B:{}});setParameterSettings({A:{},B:{}}); }, [props.restore]);
  useEffect(() => { if (!props.replay) return; viewEpoch.current++;setLocalSubmissions(items=>items.filter(item=>item.route!==route)); const snapshot = props.replay.snapshot; setOperation(snapshot.operation); setReplaySnapshot(snapshot); setDrafts(previous => ({...previous,[snapshot.operation]:snapshot.input})); setDocuments(snapshot.documents?.join('\n') ?? ''); setModelA(snapshot.variants[0].deploymentId); setModelB(snapshot.variants[1]?.deploymentId ?? ''); setDual(snapshot.variants.length === 2); setParameters({A:snapshot.variants[0].parameters,B:snapshot.variants[1]?.parameters ?? {}});setParameterSettings({A:snapshot.variants[0].parameterSettings??{},B:snapshot.variants[1]?.parameterSettings??{}}); setResultIds([]); setAttachments([]); setAssetSessionId(snapshot.assetSessionId); }, [props.replay]);
  useEffect(() => { if (!props.inspect) return; viewEpoch.current++;setLocalSubmissions(items=>items.filter(item=>item.route!==route)); const run=props.inspect.run;setOperation(run.snapshot.operation);setResultIds([run.id]);setConversationId(run.conversationId??undefined);setAssetSessionId(run.snapshot.assetSessionId);setModelA(run.snapshot.deploymentId);setDual(false);setAttachments([]);setReplaySnapshot(undefined);setDrafts(previous=>({...previous,[run.snapshot.operation]:run.snapshot.input}));setDocuments(run.snapshot.documents?.join('\n')??'');setLastSubmission({input:{idempotencyKey:clientUuid(),mode:'experiment',operation:run.snapshot.operation,input:run.snapshot.input,attachments:run.snapshot.attachments,assetSessionId:run.snapshot.assetSessionId,documents:run.snapshot.documents,variants:[{side:run.side as Side,deploymentId:run.snapshot.deploymentId,parameters:run.snapshot.parameters}]},runIds:[run.id]});setDebugRunId(run.id); setDebugSide(run.side as Side); setDebugAttemptId(props.inspect.attemptId ?? ''); setDebugTab('响应'); setDebugOpen(true); }, [props.inspect]);
  useEffect(() => { const element = scrollRef.current; if (element && following.current && element.scrollHeight > element.clientHeight + 1) element.scrollTop = element.scrollHeight - element.clientHeight; }, [shownRuns.map(run => `${run.id}:${run.text.length}:${run.status}`).join('|'),localSubmissions]);
  useEffect(() => { if (!debugOpen) return; const close = (event:KeyboardEvent) => { if (event.key === 'Escape' && !event.defaultPrevented && !document.querySelector('[data-radix-popper-content-wrapper]')) { setDebugOpen(false); debugTrigger.current?.focus(); } }; window.addEventListener('keydown',close); return () => window.removeEventListener('keydown',close); }, [debugOpen]);
  const openDebug = (run:RunView) => { setDebugRunId(run.id); setDebugSide(run.side as Side); setDebugAttemptId(''); setDebugTab('响应'); setDebugOpen(true); };
  const ensureAssetSession = async () => { if (assetSessionId) return assetSessionId; const epoch=viewEpoch.current; const session = await post<{id:string}>('/asset-sessions',{kind:isChat?'conversation':'experiment'}); if(epoch===viewEpoch.current)setAssetSessionId(session.id); return session.id; };
  const chooseTemplate=()=>{selection.current={start:inputRef.current?.selectionStart??draft.length,end:inputRef.current?.selectionEnd??draft.length};setTemplateTarget('input');};
  const composerShellRef = useRef<HTMLDivElement>(null);
  const composerTopRef = useRef<number | null>(null);
  const isEmptyConversation = !isMedia && groups.length === 0 && visibleSubmissions.length === 0;
  useLayoutEffect(() => {
    const prevTop = composerTopRef.current;
    composerTopRef.current = null;
    const node = composerShellRef.current;
    if (prevTop === null || !node || typeof node.animate !== 'function') return;
    if (typeof matchMedia !== 'undefined' && matchMedia('(prefers-reduced-motion: reduce)').matches) return;
    const delta = prevTop - node.getBoundingClientRect().top;
    if (Math.abs(delta) > 4) {
      node.animate([{ transform: `translateY(${delta}px)` }, { transform: 'translateY(0)' }], { duration: 420, easing: 'cubic-bezier(0.22, 1, 0.36, 1)' });
    }
  }, [isEmptyConversation]);
  const submit = async (event?:FormEvent) => { event?.preventDefault(); if (submissionLock.current || busy || running || uploading || uncertainSubmission) return; if(!ENABLE_VECTOR&&isVectorOperation(operation)){setError('当前版本暂未开放向量实验');return;} setError(''); if (!deploymentA || (dual && !deploymentB)) { setError('请先创建适用于此操作的模型配置，并启用凭据。'); return; } if (attachments.length && !attachmentsAllowed) { setError('当前操作或 A/B 模型不支持这些附件，请移除附件或切换支持视觉的模型。'); return; } if (!draft.trim() && operation !== 'asr') { inputRef.current?.focus(); return; } if (['asr','image-edit'].includes(operation) && !attachments.length && !replaySnapshot?.attachments.length) { setError('请先上传所需的音频或图像文件。'); return; }
    if (isEmptyConversation && composerShellRef.current) composerTopRef.current = composerShellRef.current.getBoundingClientRect().top;
    const epoch=viewEpoch.current,localId=clientUuid(),submittedDraft=draft,submittedKey=draftKey,sentAssets=attachments.map(asset=>asset.id);
    submissionLock.current=true;setBusy(true);setLocalSubmissions(items=>[...items,{id:localId,text:submittedDraft.trim()||'识别上传的音频',phase:'preparing',route}]);
    if(isChat)setDrafts(previous=>({...previous,[submittedKey]:previous[submittedKey]===submittedDraft?'':previous[submittedKey]??''}));
    let dispatched=false;
    try {
      const sessionId=await ensureAssetSession();
      const input:Submit = replaySnapshot ? {...replaySnapshot,idempotencyKey:clientUuid(),assetSessionId:sessionId,mode:'experiment',conversationId:undefined} : { idempotencyKey:clientUuid(),mode:isChat?'conversation':'experiment',operation,promptTemplate:templateUses[draftKey],input:draft.trim() || '识别上传的音频',attachments:attachments.map(asset => asset.id),assetSessionId:sessionId,...(isChat && conversationId ? {conversationId} : {}),...(operation === 'rerank' ? {documents:documents.split('\n').map(value=>value.trim()).filter(Boolean)} : operation === 'embedding' ? {documents:draft.split('\n').map(value=>value.trim()).filter(Boolean)} : {}),variants:[{side:'A',deploymentId:deploymentA.id,parameters:parameters.A,parameterSettings:parameterSettings.A,systemPromptTemplate:templateUses.systemA},...(dual && deploymentB ? [{side:'B' as const,deploymentId:deploymentB.id,parameters:parameters.B,parameterSettings:parameterSettings.B,systemPromptTemplate:templateUses.systemB}] : [])] };
      input.idempotencyKey=localId;
      setLocalSubmissions(items=>items.map(item=>item.id===localId?{...item,phase:'sending'}:item));
      dispatched=true;
      const created=await post<RunView[]>('/runs',input);
      if(!created.length)throw new Error('提交未返回运行标识，请先核对模型记录');
      upsert(created);
      if(currentRoute.current!==route||viewEpoch.current!==epoch){setLocalSubmissions(items=>items.filter(item=>item.id!==localId));return;}
      setResultIds(created.map(run=>run.id));
      if(isChat){setConversationId(created[0]?.conversationId??undefined);setTemplateUses(previous=>{const next={...previous};if(next[submittedKey]===templateUses[submittedKey])delete next[submittedKey];return next;});}
      setLocalSubmissions(items=>items.filter(item=>item.id!==localId));
      setLastSubmission({input,runIds:created.map(run=>run.id)});
      setAttachments(items=>items.filter(asset=>!sentAssets.includes(asset.id)));
      setDebugRunId(created.find(run=>run.side===debugSide)?.id??created[0]?.id??'');setDebugAttemptId('');following.current=true;
    } catch(err){
      const unknown=dispatched&&submissionMayHaveBeenAccepted(err),message=errorText(err);
      setLocalSubmissions(items=>items.map(item=>item.id===localId?{...item,phase:unknown?'unknown':'failed',error:unknown?`请求编号 ${localId}`:message}:item));
      if(currentRoute.current!==route||viewEpoch.current!==epoch)return;
      if(isChat&&!unknown)setDrafts(previous=>({...previous,[submittedKey]:previous[submittedKey]||submittedDraft}));
      setError(unknown?message+'；提交结果未知，请先在模型记录核对。不会自动重发。':message);
    } finally{submissionLock.current=false;setBusy(false);}
  };
  const upload = async (files:FileList|null) => { if (!files?.length) return; if (!attachmentsAllowed) { setError('当前操作或模型不支持附件。双模型需同时支持视觉输入。'); return; } setUploading(true); setError(''); try { const sessionId = await ensureAssetSession(); for (const file of Array.from(files).slice(0,8-attachments.length)) { if (operation === 'asr' ? !file.type.startsWith('audio/') : !file.type.startsWith('image/')) { setError(operation === 'asr' ? '语音识别仅支持音频附件。' : '当前操作仅支持图片附件。'); continue; } const form = new FormData(); form.append('file',file); const asset = await api<ArtifactView>(`/artifacts?sessionId=${sessionId}`,{method:'POST',body:form}); if (asset.status !== 'ready') { setError('附件上传后归档未完成，请重新上传。'); continue; } setAttachments(previous => [...previous.filter(item=>item.id!==asset.id),asset]); } } catch (err) { setError(errorText(err)); } finally { setUploading(false); if (fileRef.current) fileRef.current.value = ''; } };
  const stopAll = async () => { const active = shownRuns.filter(run=>isActive(run.status)&&!(run.snapshot.operation==='video'&&run.status!=='queued'&&(!run.snapshot.capabilities.cancel||!run.snapshot.endpoint?.cancelUrlTemplate))); const results = await Promise.allSettled(active.map(async run=>{await post(`/runs/${run.id}/cancel`);return api<RunView>(`/runs/${run.id}`);}));const updated=results.flatMap(result=>result.status==='fulfilled'?[result.value]:[]);upsert(updated);const failed=results.filter(result=>result.status==='rejected');if(failed.length)notify(`${failed.length} 个运行未能停止，请分别查看状态。`); };
  const switchOperation = (next:Operation) => { if(busy||running||uncertainSubmission)return;viewEpoch.current++;setLocalSubmissions(items=>items.filter(item=>item.route!==route));setOperation(next); setTemplateUses(previous=>{const next={...previous};delete next.systemA;delete next.systemB;return next;}); setLastSubmission(undefined); setParameters({A:{},B:{}});setParameterSettings({A:{},B:{}}); setAttachments([]); setResultIds([]); setReplaySnapshot(undefined); setError(''); };
  const modelPicker = (side:Side,showSide=true) => <ModelPickerControl key={side} side={side} showSide={showSide} value={(side==='A'?deploymentA:deploymentB)?.id} options={modelOptions} disabled={busy||running||uncertainSubmission||Boolean(replaySnapshot)} onChange={id=>{if(side==='A')setModelA(id);else setModelB(id);setParameters(previous=>({...previous,[side]:{}}));setParameterSettings(previous=>({...previous,[side]:{}}));setTemplateUses(previous=>{const next={...previous};delete next[`system${side}`];return next;});if(isChat&&conversationId)notify(`${side} 下一轮将基于当前已完成上下文创建新模型分支，历史记录保留。`);}}/>;
  const parameterKeys: Partial<Record<Operation,(keyof Parameters)[]>> = { image:['size','n','quality'], 'image-edit':['size','n','quality'], tts:['voice','speed','response_format'], asr:['language'], video:['seconds','size'] };
  const mediaParameters = deploymentA?.config.capabilities.parameters.filter(key=>parameterKeys[operation]?.includes(key)) ?? [];
  const setParameter = (key:keyof Parameters, value:string|number|undefined) => setParameters(previous=>({...previous,A:parametersSchema.parse({...previous.A,[key]:value})}));
  const attachmentInput = <input ref={fileRef} className="sr-only" type="file" aria-label="选择附件" multiple disabled={!attachmentsAllowed} accept={operation==='asr'?'audio/*':'image/png,image/jpeg,image/webp'} onChange={event=>void upload(event.target.files)}/>;
  const attachmentChips = attachments.length>0&&<div className="attachments">{attachments.map(asset=><span key={asset.id}><Paperclip />{asset.name}<button type="button" aria-label={`移除附件 ${asset.name}`} onClick={()=>setAttachments(previous=>previous.filter(item=>item.id!==asset.id))}><X /></button></span>)}</div>;
  const pendingTurns=visibleSubmissions.map(item=><section className="pending-user-turn" key={item.id} data-client-message-id={item.id}><div className="user-line"><div className="user-message">{item.text}<SubmissionFeedback phase={item.phase} error={item.error}/></div></div></section>);
  const mediaIcon = route === 'image' ? <ImageIcon /> : route === 'video' ? <Video /> : operation === 'asr' ? <Mic /> : <Volume2 />;
  const mediaInspirations = (operation === 'image' || operation === 'image-edit' || operation === 'video' || operation === 'tts') ? MEDIA_INSPIRATIONS[operation] : [];
  const selectedRatio = String(parameters.A.size ?? deploymentA?.config.parameters.size ?? '');
  const mediaResults = <div className={`media-results ${operation==='image'||operation==='image-edit'?'image-results':''}`}>{visibleSubmissions.map(item=><article className="media-submission" key={item.id}><p>{item.text}</p><SubmissionFeedback phase={item.phase} error={item.error}/></article>)}{shownRuns.length ? shownRuns.map(run=><RunResult key={run.id} run={run} update={upsert} debug={openDebug} notify={notify} isAdmin={props.isAdmin} reconnecting={props.reconnecting.includes(run.id)} presentation={route==='image'?'image':route==='audio'?'audio':'video'} />) : visibleSubmissions.length?null:<div className={`media-empty ${route==='video'?'video-empty':''}`}><span className="media-empty-icon" aria-hidden="true">{mediaIcon}</span><span>{route==='image'?(operation==='image-edit'?'图像编辑画布':'图像生成画布'):route==='audio'?(operation==='tts'?'语音合成预览':'语音转写结果'):'视频生成预览'}</span><p>{available.length?'在左侧选择模型、设置参数并输入描述后点击运行，结果将在此实时呈现。':'尚未配置适用于当前模态的模型，请先前往模型管理新增模型。'}</p>{!available.length&&<Button variant="default" onClick={props.onConfigure}>配置模型</Button>}</div>}</div>;
  const newConversation=()=>{viewEpoch.current++;setLocalSubmissions(items=>items.filter(item=>item.route!==route));setConversationId(undefined);setAssetSessionId(undefined);setAttachments([]);setReplaySnapshot(undefined);setResultIds([]);setDebugRunId('');setDraft('');setError('');};
  const requestNewConversation=()=>{if(running||busy||uncertainSubmission||draft.trim()||attachments.length)setNewConfirm(true);else newConversation();};
  const toggleDebug=()=>setDebugOpen(open=>{if(!open&&!debugRunId){const latest=[...shownRuns].reverse().find(run=>run.side===debugSide);if(latest){setDebugRunId(latest.id);setDebugAttemptId('');}}return !open;});
  if (route === 'decision') {
    return (
      <DecisionWorkbench
        topbar={{
          sidebarOpen: props.sidebarOpen,
          openSidebar: props.onOpenSidebar,
          environment: props.environment,
          mockEnabled: props.mockEnabled,
        }}
        modalities={props.modalities}
        deployments={deployments}
        onConfigure={props.onConfigure}
        notify={notify}
      />
    );
  }
  return <div className={`workarea ${debugOpen ? 'panel-open' : ''}`} data-testid="workarea"><section className="workbench-main"><div className={`chat-page ${isMedia?'media-page':'conversation-page'} ${dual?'dual-mode':''}`}>{isChat?<ChatTopbar modalities={props.modalities} ref={debugTrigger} dual={dual} running={running||busy||uncertainSubmission} sidebarOpen={props.sidebarOpen} debugOpen={debugOpen} environment={props.environment} role={props.role} mockEnabled={props.mockEnabled} toggleMode={setDual} openSidebar={props.onOpenSidebar} toggleDebug={toggleDebug} newConversation={requestNewConversation}/>:null}
    {!isChat&&<WorkbenchTopbar sidebarOpen={props.sidebarOpen} openSidebar={props.onOpenSidebar} environment={props.environment} mockEnabled={props.mockEnabled} modes={<>{props.modalities}{route === 'image' && <><span className="topbar-mode-divider" aria-hidden="true" /><div className="segment">{(['image','image-edit'] as const).map(value => <button key={value} className={operation === value ? 'active' : ''} disabled={busy||running||uncertainSubmission} onClick={()=>switchOperation(value)}>{operationLabels[value]}</button>)}</div></>}{route === 'audio' && <><span className="topbar-mode-divider" aria-hidden="true" /><div className="segment">{(['tts','asr'] as const).map(value => <button key={value} className={operation === value ? 'active' : ''} disabled={busy||running||uncertainSubmission} onClick={()=>switchOperation(value)}>{operationLabels[value]}</button>)}</div></>}{route === 'vector' && <><span className="topbar-mode-divider" aria-hidden="true" /><div className="segment">{(['embedding','rerank'] as const).map(value => <button key={value} className={operation === value ? 'active' : ''} disabled={busy||running||uncertainSubmission} onClick={()=>switchOperation(value)}>{operationLabels[value]}</button>)}</div></>}{!isMedia&&<><span className="topbar-mode-divider" aria-hidden="true" /><div className="segment" aria-label="运行模式"><button className={!dual?'active':''} aria-pressed={!dual} disabled={running} onClick={()=>setDual(false)}>单模型</button><button className={dual?'active':''} aria-pressed={dual} disabled={running} onClick={()=>setDual(true)}>双模型</button></div></>}</>}><Button disabled={!lastSubmission} onClick={()=>{setExperimentName(lastSubmission?.input.input.slice(0,50)??'');setSaveOpen(value=>!value);}}><Save/>保存实验</Button><Button ref={debugTrigger} aria-controls="debug-panel" aria-expanded={debugOpen} onClick={toggleDebug}><SlidersHorizontal/>调试</Button><Button onClick={requestNewConversation}><Plus/>新对话</Button></WorkbenchTopbar>}
    {running&&shownRuns.some(run=>isActive(run.status)&&!(run.snapshot.operation==='video'&&run.status!=='queued'&&(!run.snapshot.capabilities.cancel||!run.snapshot.endpoint?.cancelUrlTemplate)))&&<div className="stop-all-row"><span className="hint">各分支独立运行，停止不会删除已返回内容。</span><Button variant="ghost" size="sm" onClick={()=>void stopAll()}><Square/>全部停止</Button></div>}
    {!isMedia&&<div className={`model-pickers ${dual?'dual':''}`}>{(['A',...(dual?['B']:[])] as Side[]).map(side=>modelPicker(side))}</div>}
    {replaySnapshot && <div className="inline-note">正在重放保存的实验快照；输入、模型版本和参数保持冻结。<Button variant="ghost" onClick={()=>setReplaySnapshot(undefined)}>改为新实验</Button></div>}
    {saveOpen && <form className="inline-form" onSubmit={async event=>{event.preventDefault();if(!lastSubmission)return;setSaveBusy(true);try{await post('/experiments',{name:experimentName,snapshot:lastSubmission.input,runIds:lastSubmission.runIds});notify('实验快照已保存，可从历史记录重放');setSaveOpen(false);}catch(err){notify(errorText(err));}finally{setSaveBusy(false);}}}><Input aria-label="实验名称" value={experimentName} required maxLength={120} onChange={event=>setExperimentName(event.target.value)} /><Button type="submit" variant="default" loading={saveBusy} loadingLabel="保存中…" disabled={saveBusy}>保存快照</Button><Button size="icon" aria-label="取消保存实验" onClick={()=>setSaveOpen(false)}><X /></Button></form>}
    {isMedia ? <div className={`media-studio media-split media-${route}`}>
      <form className="media-controls" onSubmit={event=>void submit(event)}>
        <div className="media-section-card">
          <div className="media-section-header">
            <span className="media-section-title"><Cpu />模型选择</span>
          </div>
          {modelPicker('A',false)}
        </div>
        {(route==='image'||route==='video'||mediaParameters.length>0)&&<div className="media-section-card">
          <div className="media-section-header">
            <span className="media-section-title"><SlidersHorizontal />生成参数</span>
          </div>
          {(route==='image'||route==='video')&&mediaParameters.includes('size')&&<Field label="画面比例">
            <div className="media-ratio-grid" role="group" aria-label="画面比例">
              {IMAGE_RATIOS.map(ratio=><button key={ratio.value||'auto'} type="button" className={`media-ratio-btn ${selectedRatio===ratio.value?'active':''}`} aria-pressed={selectedRatio===ratio.value} onClick={()=>setParameter('size',ratio.value||undefined)}><span className={`media-ratio-frame media-ratio-frame--${ratio.frame}`} aria-hidden="true"/><span>{ratio.label}</span></button>)}
            </div>
          </Field>}
          {mediaParameters.filter(key=>!((route==='image'||route==='video')&&key==='size')).length>0&&<ParameterFields supported={mediaParameters.filter(key=>!((route==='image'||route==='video')&&key==='size'))} value={{...deploymentA?.config.parameters,...parameters.A}} change={next=>setParameters(previous=>({...previous,A:next}))}/>}
          {mediaParameters.length===0&&<p className="hint">当前模型使用默认生成参数。</p>}
        </div>}
        <div className="media-section-card">
          <div className="media-section-header">
            <span className="media-section-title"><Sparkles />{operation==='asr'?'识别提示（可选）':operation==='tts'?'合成文本':'画面与内容描述'}</span>
            {operation!=='asr'&&<Tooltip content="选择提示词模板"><Button type="button" size="icon" variant="ghost" aria-label="选择提示词" disabled={Boolean(replaySnapshot)} onClick={chooseTemplate}><TextQuote/></Button></Tooltip>}
          </div>
          <Textarea ref={inputRef} data-testid="chat-input" aria-label={operation==='asr'?'识别提示（可选）':'输入内容'} value={draft} readOnly={Boolean(replaySnapshot)} onChange={event=>setDraft(event.target.value)} placeholder={operation==='asr'?'可补充语言、说话人或专业术语提示…':operation==='tts'?'输入需要合成语音的文本内容…':operation==='video'?'描述主体动作、镜头运动、光线与氛围…':'描述画面主体、构图、材质、风格与细节…'} rows={5}/>
          {mediaInspirations.length>0&&!replaySnapshot&&<div className="media-prompt-chips">{mediaInspirations.map(item=><button key={item.label} type="button" className="media-prompt-chip" onClick={()=>{setDraft(item.prompt);requestAnimationFrame(()=>inputRef.current?.focus());}}>{item.label}</button>)}</div>}
        </div>
        {attachmentInput}
        {(operation==='image-edit'||operation==='asr'||(operation==='video'&&attachmentsAllowed))&&<div className="media-section-card">
          <div className="media-section-header">
            <span className="media-section-title"><Paperclip />{operation==='asr'?'待识别音频':'参考图像'}</span>
          </div>
          <button type="button" className="media-upload" onClick={()=>{fileRef.current?.click();}} disabled={uploading||Boolean(replaySnapshot)||!attachmentsAllowed}>
            <span className="media-upload-icon" aria-hidden="true"><Paperclip/></span>
            <span className="media-upload-copy">
              <span>{uploading?'正在上传…':operation==='asr'?'点击上传音频文件':'点击添加参考图'}</span>
              <small>{operation==='asr'?'支持常见音频格式（mp3 / wav / m4a 等）':'支持 PNG / JPEG / WebP 图片'}</small>
            </span>
          </button>
          {attachmentChips}
        </div>}
        <div className="media-run-bar">
          <ErrorMessage message={error}/>
          <Button className="full media-run" type="submit" variant="default" disabled={busy||running||uncertainSubmission||uploading||!deploymentA||(!draft.trim()&&operation!=='asr')} aria-label="运行"><ArrowUp />{busy?'提交中…':operation==='asr'?'开始识别':operation==='tts'?'生成语音':operation==='video'?'生成视频':operation==='image-edit'?'开始编辑图像':'生成图像'}</Button>
        </div>
      </form>
      <section className="media-output">
        <div className="media-output-head">
          <div className="media-output-title">
            <span className="media-output-badge" aria-hidden="true">{mediaIcon}</span>
            <h2>{route==='image'?'图像预览':operation==='tts'?'音频预览':operation==='asr'?'识别结果':'视频预览'}</h2>
          </div>
          {shownRuns.length>0&&<span className="media-output-count">共 {shownRuns.length} 条结果</span>}
        </div>
        <div className="chat-scroll media-scroll" ref={scrollRef} data-testid="chat-scroll">{mediaResults}</div>
      </section>
    </div> : (() => {
      const quickPrompts = ['帮我总结这份技术方案的核心要点', '对比微服务与单体架构的适用场景', '写一条统计近 7 天活跃用户的 SQL', '将这段产品说明润色得更简洁专业'];
      return <div className={`chat-stage ${isEmptyConversation ? 'is-empty' : 'is-active'}`}>
        {!isEmptyConversation && (dual
          ? <DualConversation groups={groups} pending={pendingTurns.length?pendingTurns:undefined} renderRun={run=><RunResult key={run.id} run={run} update={upsert} debug={openDebug} notify={notify} isAdmin={props.isAdmin} reconnecting={props.reconnecting.includes(run.id)}/>}/>
          : <div className="chat-scroll" ref={scrollRef} data-testid="chat-scroll" onScroll={()=>{const element=scrollRef.current;if(element)following.current=element.scrollHeight-element.scrollTop-element.clientHeight<70;}}><div className="conversation">{groups.map(group=><section className="turn" key={group[0].turnId}><div className="user-line"><div className="user-message">{group[0].snapshot.input}{group[0].snapshot.attachments.length>0&&<div className="hint">包含 {group[0].snapshot.attachments.length} 个附件</div>}</div></div><div className="answer-scroll"><div className={`answer-grid ${group.length===1?'single':''}`}>{group.map(run=><RunResult key={run.id} run={run} update={upsert} debug={openDebug} notify={notify} isAdmin={props.isAdmin} reconnecting={props.reconnecting.includes(run.id)} />)}</div></div></section>)}{pendingTurns}</div></div>)}
        {isEmptyConversation && <div className="chat-empty-header" data-testid="chat-scroll">
          <h1 className="chat-empty-title">{available.length ? (isChat ? (dual ? '双模型对比对话' : '有什么可以帮你？') : '开始一次模型实验') : '先连接一个模型'}</h1>
          <p className="chat-empty-sub">{available.length ? (dual ? '同一条输入，两个模型并行生成对比结果。' : '输入问题即可开始；需要调整系统提示词或参数时打开右上角「调试」。') : '新增模型配置后即可开始对话与实验。'}</p>
          {!available.length && <div className="chat-empty-cta"><Button variant="default" onClick={props.onConfigure}>配置模型</Button></div>}
        </div>}
        <ErrorMessage message={error}/>
        {(available.length > 0 || !isEmptyConversation) && <div ref={composerShellRef} className="chat-composer-shell">
          <FloatingComposer ref={inputRef} value={draft} busy={busy} running={running} uploading={uploading} disabled={busy||running||uncertainSubmission||uploading||!deploymentA||!draft.trim()||(!ENABLE_VECTOR&&isVectorOperation(operation))} attachmentsAllowed={attachmentsAllowed} readOnly={Boolean(replaySnapshot)} actionLabel={isChat?'发送':'运行'} placeholder={operation==='embedding'?'每行一条输入文本':operation==='rerank'?'输入重排查询':'给模型发送消息…'} fileInput={attachmentInput} attachmentChips={attachmentChips} onChange={setDraft} onUpload={()=>{fileRef.current?.click();}} onSubmit={()=>void submit()} onTemplate={operation!=='embedding'&&operation!=='rerank'?chooseTemplate:undefined}>
            {operation==='rerank'&&<Field label="待重排文档（每行一条）"><Textarea aria-label="待重排文档" rows={3} value={documents} readOnly={Boolean(replaySnapshot)} onChange={event=>setDocuments(event.target.value)} placeholder="第一条候选文档\n第二条候选文档" required /></Field>}
          </FloatingComposer>
        </div>}
        {isEmptyConversation && isChat && available.length > 0 && <div className="chat-empty-chips">{quickPrompts.map(text => <button key={text} type="button" onClick={() => { setDraft(text); requestAnimationFrame(() => inputRef.current?.focus()); }}>{text}</button>)}</div>}
      </div>;
    })()}
    </div></section>
    {submissionGuard}
    {templateTarget&&<PromptTemplatePickerDialog open onOpenChange={open=>{if(!open){setTemplateTarget(null);requestAnimationFrame(()=>inputRef.current?.focus());}}} operation={templateTarget!=='input'?PROMPT_SCENE_OPERATION.system_prompt:promptOperationFor(route,operation)} currentValue={templateTarget==='input'?draft:parameters[templateTarget].system??''} selectionStart={selection.current.start} selectionEnd={selection.current.end} system={templateTarget!=='input'} onApply={(value,snapshot)=>{const key=templateTarget==='input'?draftKey:`system${templateTarget}`;setTemplateUses(previous=>({...previous,[key]:{templateId:snapshot.promptTemplateId,templateVersion:snapshot.promptTemplateVersion,variables:snapshot.promptTemplateVariables}}));if(templateTarget==='input')setDraft(value);else{setParameters(previous=>({...previous,[templateTarget]:{...previous[templateTarget],system:value}}));setParameterSettings(previous=>({...previous,[templateTarget]:{...previous[templateTarget],system:{mode:'custom',value}}}));}setTemplateTarget(null);requestAnimationFrame(()=>{if(key===draftKey)inputRef.current?.focus();else document.querySelector<HTMLTextAreaElement>('[aria-label="系统提示词"]')?.focus();});}}/>}
    <DebugPanel onSystemTemplate={()=>setTemplateTarget(debugSide)} open={debugOpen} side={debugSide} tab={debugTab} operation={operation} deployment={selectedDeployment} parameterSettings={parameterSettings[debugSide]} selectedRun={selectedRun} selectedAttempt={selectedAttempt} candidates={debugCandidates} onClose={()=>{setDebugOpen(false);debugTrigger.current?.focus();}} onSide={side=>{const current=debugRunId?runs.find(run=>run.id===debugRunId):undefined;const paired=current?runs.find(run=>run.turnId===current.turnId&&run.side===side):undefined;const latest=[...shownRuns].reverse().find(run=>run.side===side);setDebugSide(side);setDebugRunId(paired?.id??latest?.id??'');setDebugAttemptId('');}} onTab={setDebugTab} onParameters={next=>{setParameters(previous=>({...previous,[debugSide]:next}));if(!next.system)setTemplateUses(previous=>{const copy={...previous};delete copy[`system${debugSide}`];return copy;});}} onParameterSettings={next=>setParameterSettings(previous=>({...previous,[debugSide]:next}))} onRun={id=>{setDebugRunId(id);setDebugAttemptId('');}} onAttempt={setDebugAttemptId} notify={notify}/>
    <Dialog open={newConfirm} onOpenChange={setNewConfirm}><DialogContent><DialogTitle>新建对话？</DialogTitle><DialogDescription>{uncertainSubmission?'原提交结果仍未知，请先记录消息上的请求编号并在模型记录核对。新对话不会重发原请求；当前输入与附件选择将清空。':'未发送的输入和附件选择将清空。正在运行的请求继续执行，已有记录可在历史中查看。'}</DialogDescription><div className="dialog-actions"><Button onClick={()=>setNewConfirm(false)}>取消</Button><Button variant="default" disabled={busy} onClick={()=>{newConversation();setNewConfirm(false);}}>确认新建</Button></div></DialogContent></Dialog>
  </div>;
}
