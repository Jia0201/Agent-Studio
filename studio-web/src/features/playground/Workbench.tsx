import { useEffect, useLayoutEffect, useRef, useState, type ReactNode } from 'react';
import { ArrowUp, CircleAlert, Cpu, Image as ImageIcon, Mic, Paperclip, RotateCcw, Save, SlidersHorizontal, Sparkles, TextQuote, Video, Volume2, X } from 'lucide-react';
import { Button, Dialog, DialogContent, DialogTitle, DialogDescription, ErrorMessage, Field, Input, Textarea, Tooltip } from '@/shared/ui';
import { isActive, operationLabels, parametersSchema, type ArtifactView, type ParameterSettings, type Parameters, type RunView, type Submit, type Operation } from '@agent-studio/contracts/legacy/index';
import { api, errorText, post, type Credential, type Deployment, type Provider } from '@/shared/api/client';
import type { Route } from '@/router';
import { ChatTopbar } from './ChatTopbar';
import { DecisionWorkbench } from './DecisionWorkbench';
import { ModelPicker as ModelPickerControl, type ModelOption } from './ModelPicker';
import { FloatingComposer } from './FloatingComposer';
import { DebugPanel } from './DebugPanel';
import { PromptTemplatePickerDialog } from '@/features/prompts/PromptTemplatePickerDialog';
import { ENABLE_VECTOR, isVectorOperation } from '@/shared/config/features';
import { useConversationScroll } from './useConversationScroll';
import { DualConversation } from './DualConversation';
import { clientUuid } from '@/shared/lib/uuid';
import {SubmissionFeedback,submissionMayHaveBeenAccepted,type LocalSubmission} from '@/shared/ui/SubmissionFeedback';
import {useNavigationGuard} from '@/features/studio/useNavigationGuard';
import { promptReference, type PromptSnapshot } from '@/shared/lib/promptTypes';
import { ParameterFields } from './components/ParameterFields';
import { AssetResults } from './components/AssetResults';
import { RunResult } from './components/RunResult';
import { AttachmentImage, UserMessage } from './components/UserMessage';
import { MAX_IMAGE_BYTES } from './useAttachmentImage';
import './components/media-studio.css';
import './components/model-workbench.css';
import './components/playground-motion.css';

export { AssetResults, ParameterFields };

type Side = 'A' | 'B';
type ChatRetry = { draft: string; input: Submit; keepDraft: boolean };
type PendingTurn = LocalSubmission & { route: Route; attachments: string[]; retry?: ChatRetry };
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
export function Workbench(props: Props) {
  const { route, deployments, credentials = [], providers = [], runs, upsert, notify } = props;
  const [templateTarget,setTemplateTarget]=useState<'input'|'A'|'B'|null>(null);
  const [templateUses,setTemplateUses]=useState<Record<string, PromptSnapshot>>({});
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
  const [localSubmissions,setLocalSubmissions]=useState<PendingTurn[]>([]);
  const visibleSubmissions=localSubmissions.filter(item=>item.route===route);
  const failedChat = visibleSubmissions.find(item => item.retry)?.retry;
  const clearFailedChat = () => {
    if (failedChat) setLocalSubmissions(items => items.filter(item => item.retry !== failedChat));
  };
  const uncertainSubmission=visibleSubmissions.some(item=>item.phase==='unknown');
  const currentRoute=useRef(route);currentRoute.current=route;
  const submissionGuard=useNavigationGuard(props.visible && uncertainSubmission,{title:"离开当前对话？",description:"提交结果仍未知。请先记录消息上的请求编号，并到模型记录核对；离开不会取消或重发原请求。",stayLabel:"留在对话",leaveLabel:"离开并保留原提交"});
  const [busy,setBusy] = useState(false), [uploading,setUploading] = useState(false), [error,setError] = useState('');
  const [lastSubmission,setLastSubmission] = useState<{ input:Submit; runIds:string[] }>(), [experimentName,setExperimentName] = useState(''), [saveOpen,setSaveOpen] = useState(false), [saveBusy,setSaveBusy] = useState(false);
  const [replaySnapshot,setReplaySnapshot] = useState<Submit>();
  const inputRef = useRef<HTMLTextAreaElement>(null), fileRef = useRef<HTMLInputElement>(null), debugTrigger = useRef<HTMLButtonElement>(null);
  const { scrollRef, following } = useConversationScroll();
  const previousRoute = useRef(route);
  const isChat = route === 'chat';
  const draftKey = isChat ? 'conversation' : operation;
  const draft = drafts[draftKey] ?? '';
  const setDraft = (value:string) => setDrafts(previous => ({...previous,[draftKey]:value}));
  const isDeploymentReady = (deployment: Deployment) => deployment.available !== undefined ? deployment.available : credentials.length > 0 ? credentials.some(credential => credential.id === deployment.credentialId && credential.enabled && !credential.revoked) : true;
  const isVision = route === 'text' && operation === 'chat';
  const candidates = isVision
    ? deployments.filter(({ config }) => config.capabilities.vision && config.capabilities.operations.includes('chat'))
    : deployments;
  const available = candidates.filter(deployment => deployment.config.capabilities.operations.includes(operation) && isDeploymentReady(deployment));
  const modelOptions: ModelOption[] = candidates.map(deployment => {
    const supports = deployment.config.capabilities.operations.includes(operation);
    const ready = isDeploymentReady(deployment);
    return {
      id: deployment.id, name: deployment.name, model: deployment.config.model,
      provider: deployment.sourceName || providers.find(provider => provider.id === deployment.providerId)?.name || '',
      disabled: !supports || !ready, reason: !supports ? '不支持当前操作' : !ready ? '模型不可用' : undefined,
    };
  });
  const deploymentA = available.find(deployment => deployment.id === modelA) ?? available[0];
  const deploymentB = available.find(deployment => deployment.id === modelB) ?? available.find(deployment => deployment.id !== deploymentA?.id) ?? available[0];
  const isMedia = route === 'image' || route === 'audio' || route === 'video';
  const mediaAdapter = deploymentA?.config.endpointConfig?.[operation]?.adapter;
  const wanVideo = operation === 'video' && mediaAdapter === 'dashscope-video';
  const requiresFrame = wanVideo && /^wan[0-9.]*-i2v(?:-|$)/i.test(deploymentA?.config.model ?? '');
  const textToVideo = wanVideo && /^wan[0-9.]*-t2v(?:-|$)/i.test(deploymentA?.config.model ?? '');
  const attachmentsAllowed = operation === 'chat'
    ? Boolean(deploymentA?.config.capabilities.vision && (!dual || deploymentB?.config.capabilities.vision))
    : operation === 'asr' || operation === 'image-edit'
      || (operation === 'video' && !textToVideo && Boolean(deploymentA?.config.capabilities.vision));
  const maxAttachments = operation === 'video' || operation === 'asr' ? 1 : 8;
  const acceptsWebp = operation !== 'video' && mediaAdapter !== 'dashscope-image';
  const acceptedFiles = operation === 'asr' ? 'audio/*' : 'image/png,image/jpeg' + (acceptsWebp ? ',image/webp' : '');
  const shownRuns = isChat ? runs.filter(run => run.conversationId && run.conversationId === conversationId) : runs.filter(run => resultIds.includes(run.id));
  const running = shownRuns.some(run => isActive(run.status));
  const selectedDeployment = debugSide === 'A' ? deploymentA : deploymentB;
  const debugCandidates = [...runs.filter(run => run.side === debugSide && (shownRuns.some(current => current.id === run.id) || run.id === debugRunId))].reverse();
  const selectedRun = debugRunId ? runs.find(run => run.id === debugRunId && run.side === debugSide) : undefined;
  const selectedAttempt = selectedRun?.attempts?.find(attempt => attempt.id === debugAttemptId) ?? selectedRun?.attempts?.at(-1);
  const groups = [...new Set(shownRuns.map(run => run.turnId))].map(id => shownRuns.filter(run => run.turnId === id));
  useEffect(() => { if (props.visible) { setError(''); if (previousRoute.current !== route) { setOperation(routeOperation(route)); viewEpoch.current++; setAttachments([]); setAssetSessionId(route === 'chat' ? shownRuns.at(-1)?.snapshot.assetSessionId : undefined); setReplaySnapshot(undefined); setResultIds([]); setLastSubmission(undefined); setParameters({A:{},B:{}}); setParameterSettings({A:{},B:{}}); setTemplateUses(previous=>{const next={...previous};delete next.systemA;delete next.systemB;return next;}); setDebugSide('A'); if (route === 'image' || route === 'audio' || route === 'video') setDual(false); previousRoute.current = route; } } }, [route, props.visible]);
  useEffect(() => { if (!props.restore) return; viewEpoch.current++;setLocalSubmissions(items=>items.filter(item=>item.route!==route)); setConversationId(props.restore.conversationId); const latestA = props.restore.runs.filter(run => run.side === 'A').at(-1), latestB = props.restore.runs.filter(run => run.side === 'B').at(-1); setModelA(latestA?.snapshot.deploymentId ?? ''); setModelB(latestB?.snapshot.deploymentId ?? ''); setDual(Boolean(latestB)); setDebugSide('A'); setAssetSessionId(latestA?.snapshot.assetSessionId); setAttachments([]); setParameters({A:{},B:{}});setParameterSettings({A:{},B:{}}); }, [props.restore]);
  useEffect(() => { if (!props.replay) return; viewEpoch.current++;setLocalSubmissions(items=>items.filter(item=>item.route!==route)); const snapshot = props.replay.snapshot; setOperation(snapshot.operation); setReplaySnapshot(snapshot); setDrafts(previous => ({...previous,[snapshot.operation]:snapshot.input})); setDocuments(snapshot.documents?.join('\n') ?? ''); setModelA(snapshot.variants[0].deploymentId); setModelB(snapshot.variants[1]?.deploymentId ?? ''); setDual(snapshot.variants.length === 2); setDebugSide('A'); setParameters({A:snapshot.variants[0].parameters,B:snapshot.variants[1]?.parameters ?? {}});setParameterSettings({A:snapshot.variants[0].parameterSettings??{},B:snapshot.variants[1]?.parameterSettings??{}}); setResultIds([]); setAttachments([]); setAssetSessionId(snapshot.assetSessionId); }, [props.replay]);
  useEffect(() => { if (!props.inspect) return; viewEpoch.current++;setLocalSubmissions(items=>items.filter(item=>item.route!==route)); const run=props.inspect.run;setOperation(run.snapshot.operation);setResultIds([run.id]);setConversationId(run.conversationId??undefined);setAssetSessionId(run.snapshot.assetSessionId);setModelA(run.snapshot.deploymentId);setDual(false);setAttachments([]);setReplaySnapshot(undefined);setDrafts(previous=>({...previous,[run.snapshot.operation]:run.snapshot.input}));setDocuments(run.snapshot.documents?.join('\n')??'');setLastSubmission({input:{idempotencyKey:clientUuid(),mode:'experiment',operation:run.snapshot.operation,input:run.snapshot.input,attachments:run.snapshot.attachments,assetSessionId:run.snapshot.assetSessionId,documents:run.snapshot.documents,variants:[{side:run.side as Side,deploymentId:run.snapshot.deploymentId,parameters:run.snapshot.parameters}]},runIds:[run.id]});setDebugRunId(run.id); setDebugSide(run.side as Side); setDebugAttemptId(props.inspect.attemptId ?? ''); setDebugTab('响应'); setDebugOpen(true); }, [props.inspect]);
  const workarea = useRef<HTMLDivElement>(null);
  const [debugDrawer, setDebugDrawer] = useState(false);
  const debugVisible = props.visible && route !== 'decision' && debugOpen;
  const closeDebug = () => { setDebugOpen(false); debugTrigger.current?.focus(); };
  useLayoutEffect(() => {
    const area = workarea.current;
    if (!debugVisible || !area) return;
    // Measure the actual workbench, including when the Studio sidebar changes width.
    const layout = () => setDebugDrawer(area.clientWidth < 1060);
    layout();
    if (typeof ResizeObserver === 'undefined') return;
    const observer = new ResizeObserver(layout);
    observer.observe(area);
    return () => observer.disconnect();
  }, [debugVisible]);
  useEffect(() => {
    if (!debugVisible || templateTarget || newConfirm) return;
    const close = (event: KeyboardEvent) => {
      if (event.key === 'Escape' && !event.defaultPrevented && !document.querySelector('[data-radix-popper-content-wrapper]')) closeDebug();
    };
    window.addEventListener('keydown', close);
    return () => window.removeEventListener('keydown', close);
  }, [debugVisible, templateTarget, newConfirm]);
  const openDebug = (run:RunView) => { setDebugRunId(run.id); setDebugSide(run.side as Side); setDebugAttemptId(''); setDebugTab('响应'); setDebugOpen(true); };
  const ensureAssetSession = async () => { if (assetSessionId) return assetSessionId; const epoch=viewEpoch.current; const session = await post<{id:string}>('/asset-sessions',{kind:isChat?'conversation':'experiment'}); if(epoch===viewEpoch.current)setAssetSessionId(session.id); return session.id; };
  const chooseTemplate=()=>{selection.current={start:inputRef.current?.selectionStart??draft.length,end:inputRef.current?.selectionEnd??draft.length};setTemplateTarget('input');};
  const isEmptyConversation = !isMedia && groups.length === 0 && visibleSubmissions.length === 0;
  const pendingFiles = attachments.length > 0 && operation !== 'image-edit' && !requiresFrame;
  const shortcutBlocked = busy || running || uploading || uncertainSubmission || !deploymentA || !!replaySnapshot || pendingFiles;
  const submit = async (shortcut?: string, retry?: ChatRetry) => {
    if (shortcut !== undefined && shortcutBlocked) return;
    if (submissionLock.current || busy || running || uploading || uncertainSubmission) return;
    if (!ENABLE_VECTOR && isVectorOperation(operation)) {
      setError('当前版本暂未开放向量实验');
      return;
    }
    setError('');
    if (!deploymentA || (dual && !deploymentB)) {
      setError('请先创建适用于此操作的模型配置，并启用凭据。');
      return;
    }
    if (requiresFrame && !attachmentsAllowed) {
      setError('请在模型管理中启用视觉输入');
      return;
    }
    if (attachments.length && !attachmentsAllowed) {
      setError('请移除附件或切换到支持图片的模型');
      return;
    }
    if (!acceptsWebp && attachments.some(asset => asset.mime === 'image/webp')) {
      setError('请改用 PNG 或 JPEG 图片');
      return;
    }
    const submittedDraft = retry?.draft ?? shortcut ?? draft;
    const keepDraft = retry?.keepDraft ?? (shortcut !== undefined);
    if (!submittedDraft.trim() && operation !== 'asr') { inputRef.current?.focus(); return; }
    if ((operation === 'asr' || operation === 'image-edit' || requiresFrame) && !attachments.length && !replaySnapshot?.attachments.length) {
      setError(operation === 'asr' ? '请上传音频' : requiresFrame ? '请上传首帧图片' : '请上传参考图');
      return;
    }

    const epoch = viewEpoch.current, submittedKey = draftKey;
    const localId = retry?.input.idempotencyKey ?? clientUuid();
    const text = submittedDraft.trim() || '识别上传的音频';
    const variant = (side: Side, deployment: Deployment) => ({
      side, deploymentId: deployment.id, parameters: parameters[side],
      parameterSettings: parameterSettings[side], systemPromptTemplate: promptReference(templateUses['system' + side], parameters[side].system),
    });
    // Retry the original request. The composer may already contain another draft.
    const request: Submit = retry?.input ?? (replaySnapshot
      ? { ...replaySnapshot, idempotencyKey: localId, mode: 'experiment', conversationId: undefined }
      : {
        parameterBase: 'provider-default', idempotencyKey: localId,
        mode: isChat ? 'conversation' : 'experiment', operation,
        promptTemplate: shortcut === undefined ? promptReference(templateUses[draftKey], text) : undefined,
        input: text, attachments: attachments.map(asset => asset.id),
        conversationId: isChat ? conversationId : undefined,
        documents: operation === 'rerank' || operation === 'embedding'
          ? (operation === 'rerank' ? documents : submittedDraft).split('\n').map(line => line.trim()).filter(Boolean)
          : undefined,
        variants: [variant('A', deploymentA), ...(dual && deploymentB ? [variant('B', deploymentB)] : [])],
      });
    following.current = true;
    submissionLock.current = true;
    setBusy(true);
    setLocalSubmissions(items => [
      ...items.filter(item => item.route !== route || item.phase !== 'failed'),
      { id: localId, text, phase: 'preparing', route, attachments: request.attachments },
    ]);
    if (isChat && !keepDraft) setDrafts(previous => ({ ...previous, [submittedKey]: previous[submittedKey] === submittedDraft ? '' : previous[submittedKey] ?? '' }));
    let dispatched = false;
    try {
      const input: Submit = { ...request, assetSessionId: await ensureAssetSession() };
      setLocalSubmissions(items=>items.map(item=>item.id===localId?{...item,phase:'sending'}:item));
      dispatched=true;
      const created=await post<RunView[]>('/runs',input);
      if(!created.length)throw new Error('提交未返回运行标识，请先核对模型记录');
      upsert(created);
      if(currentRoute.current!==route||viewEpoch.current!==epoch){setLocalSubmissions(items=>items.filter(item=>item.id!==localId));return;}
      setResultIds(created.map(run=>run.id));
      if (isChat) {
        setConversationId(created[0]?.conversationId ?? undefined);
        if (!keepDraft) setTemplateUses(previous => {
          const next = {...previous};
          if (next[submittedKey] === templateUses[submittedKey]) delete next[submittedKey];
          return next;
        });
      }
      setLocalSubmissions(items=>items.filter(item=>item.id!==localId));
      setLastSubmission({input,runIds:created.map(run=>run.id)});
      setAttachments(items=>items.filter(asset=>!input.attachments.includes(asset.id)));
      setDebugRunId(created.find(run=>run.side===debugSide)?.id??created[0]?.id??'');setDebugAttemptId('');following.current=true;
    } catch(err){
      const unknown=dispatched&&submissionMayHaveBeenAccepted(err),message=errorText(err);
      setLocalSubmissions(items => items.map(item => item.id !== localId ? item : {
        ...item, phase: unknown ? 'unknown' : 'failed',
        error: unknown ? `请求编号 ${localId}` : message,
        retry: (isChat || isVision) && !unknown ? { draft: submittedDraft, input: request, keepDraft } : undefined,
      }));
      if(currentRoute.current!==route||viewEpoch.current!==epoch)return;
      if (isChat && !unknown && !keepDraft) setDrafts(previous=>({...previous,[submittedKey]:previous[submittedKey]||submittedDraft}));
      if (isMedia && !unknown) setError(message);
    } finally{submissionLock.current=false;setBusy(false);}
  };
  const upload = async (files: FileList | null) => {
    const selected = Array.from(files ?? []);
    if (fileRef.current) fileRef.current.value = '';
    if (!selected.length || uploading || busy || running || replaySnapshot) return;
    if (!attachmentsAllowed) { setError('所选模型不支持附件'); return; }
    if (selected.length + attachments.length > maxAttachments) {
      setError(`最多上传 ${maxAttachments} 个附件`);
      return;
    }
    if (selected.some(file => operation === 'asr' ? !file.type.startsWith('audio/') : !acceptedFiles.split(',').includes(file.type))) {
      setError(operation === 'asr' ? '请上传音频' : acceptsWebp ? '请上传 PNG、JPEG 或 WebP 图片' : '请上传 PNG 或 JPEG 图片');
      return;
    }
    if (operation !== 'asr' && [...attachments, ...selected].reduce((total, file) => total + file.size, 0) > MAX_IMAGE_BYTES) {
      setError('图片总大小不能超过 32 MB');
      return;
    }
    const epoch = viewEpoch.current;
    clearFailedChat();
    setUploading(true);
    setError('');
    try {
      const sessionId = await ensureAssetSession();
      for (const file of selected) {
        if (epoch !== viewEpoch.current) return;
        const form = new FormData();
        form.append('file', file);
        const asset = await api<ArtifactView>(`/artifacts?sessionId=${encodeURIComponent(sessionId)}`, { method: 'POST', body: form });
        if (epoch !== viewEpoch.current) return;
        if (asset.status !== 'ready') { setError('附件上传失败，请重新上传'); continue; }
        setAttachments(previous => [...previous.filter(item => item.id !== asset.id), asset]);
      }
    } catch (err) {
      if (epoch === viewEpoch.current) setError(errorText(err));
    } finally {
      setUploading(false);
    }
  };
  const switchOperation = (next:Operation) => { if(busy||running||uploading||uncertainSubmission)return;viewEpoch.current++;setLocalSubmissions(items=>items.filter(item=>item.route!==route));setOperation(next); setTemplateUses(previous=>{const next={...previous};delete next.systemA;delete next.systemB;return next;}); setLastSubmission(undefined); setParameters({A:{},B:{}});setParameterSettings({A:{},B:{}}); setAttachments([]); setResultIds([]); setReplaySnapshot(undefined); setError(''); };
  const modelPicker = (side:Side,showSide=true) => <ModelPickerControl key={side} side={side} showSide={showSide} value={(side==='A'?deploymentA:deploymentB)?.id} options={modelOptions} disabled={busy||running||uploading||uncertainSubmission||Boolean(replaySnapshot)} onChange={id=>{clearFailedChat();setError('');if(side==='A')setModelA(id);else setModelB(id);setParameters(previous=>({...previous,[side]:{}}));setParameterSettings(previous=>({...previous,[side]:{}}));setTemplateUses(previous=>{const next={...previous};delete next[`system${side}`];return next;});if(isChat&&conversationId)notify(`${side} 下一轮将基于当前已完成上下文创建新模型分支，历史记录保留。`);}}/>;
  const parameterKeys: Partial<Record<Operation,(keyof Parameters)[]>> = { image:['size','n','quality'], 'image-edit':['size','n','quality'], tts:['voice','speed','response_format'], asr:['language'], video:['seconds','size'] };
  // DashScope Wan uses resolution, ratio and duration rather than the OpenAI video fields.
  const mediaParameters = wanVideo ? [] : deploymentA?.config.capabilities.parameters.filter(key =>
    parameterKeys[operation]?.includes(key)) ?? [];
  const mediaFields = mediaParameters.filter(key => key !== 'size');
  const ratios = operation === 'video'
    ? IMAGE_RATIOS.filter(option => ['auto', 'portrait', 'landscape'].includes(option.frame))
    : IMAGE_RATIOS;
  const setParameter = (key:keyof Parameters, value:string|number|undefined) => setParameters(previous=>({...previous,A:parametersSchema.parse({...previous.A,[key]:value})}));
  const uploadDisabled = !attachmentsAllowed || busy || uploading || running || Boolean(replaySnapshot) || uncertainSubmission;
  const attachmentInput = <input ref={fileRef} className="sr-only" type="file" aria-label="选择附件"
    multiple={maxAttachments > 1} disabled={uploadDisabled} accept={acceptedFiles} onChange={event => void upload(event.target.files)} />;
  const attachmentChips = attachments.length > 0 && !(operation === 'chat' && (busy || uncertainSubmission)) && <div className="attachments">
    {attachments.map(asset => <span key={asset.id}>
      {asset.mime.startsWith('image/')
        ? <AttachmentImage id={asset.id} label={asset.name} compact />
        : <Paperclip />}
      <span className="attachment-name" title={asset.name}>{asset.name}</span>
      <button type="button" disabled={busy} aria-label={`移除附件 ${asset.name}`} onClick={() => {
        clearFailedChat();
        setError('');
        setAttachments(previous => previous.filter(item => item.id !== asset.id));
      }}><X /></button>
    </span>)}
  </div>;
  const pendingTurns = visibleSubmissions.map(item => {
    const announceOnly = (isChat || isVision) && (item.phase === 'preparing' || item.phase === 'sending');
    const feedback = !item.retry && <SubmissionFeedback phase={item.phase} error={item.error} />;
    return (
      <section className="pending-user-turn" key={item.id} data-client-message-id={item.id}>
        <UserMessage attachments={item.attachments}>{item.text}{!announceOnly && feedback}</UserMessage>
        {announceOnly && <div className="sr-only">{feedback}</div>}
      </section>
    );
  });
  const mediaIcon = route === 'image' ? <ImageIcon /> : route === 'video' ? <Video /> : operation === 'asr' ? <Mic /> : <Volume2 />;
  const mediaInspirations = (operation === 'image' || operation === 'image-edit' || operation === 'video' || operation === 'tts') ? MEDIA_INSPIRATIONS[operation] : [];
  const selectedRatio = String(parameters.A.size ?? '');
  const mediaSubmitting = visibleSubmissions.some(item => item.phase === 'preparing' || item.phase === 'sending');
  const mediaResults = (
    <div className={`media-results ${operation==='image'||operation==='image-edit'?'image-results':''}`}>
      {visibleSubmissions.filter(item => item.phase === 'unknown').map(item =>
        <SubmissionFeedback key={item.id} phase={item.phase} error={item.error} />
      )}
      {shownRuns.map(run => (
        <RunResult key={run.id} run={run} update={upsert} debug={openDebug} notify={notify}
          isAdmin={props.isAdmin} reconnecting={props.reconnecting.includes(run.id)}
          presentation={route==='image'?'image':route==='audio'?'audio':'video'} />
      ))}
      {!shownRuns.length && !uncertainSubmission && (
        <div className="media-empty" aria-busy={mediaSubmitting}>
          {available.length ? <span className="media-empty-icon" aria-hidden="true">{mediaIcon}</span>
            : <Button variant="default" onClick={props.onConfigure}>配置模型</Button>}
        </div>
      )}
    </div>
  );
  const newConversation = () => {
    viewEpoch.current++;
    setLocalSubmissions(items => items.filter(item => item.route !== route));
    setConversationId(undefined);
    setAssetSessionId(undefined);
    setLastSubmission(undefined);
    setSaveOpen(false);
    setAttachments([]);
    setReplaySnapshot(undefined);
    setResultIds([]);
    setDebugRunId('');
    setDebugAttemptId('');
    setDebugTab('参数');
    setParameters({ A: {}, B: {} });
    setParameterSettings({ A: {}, B: {} });
    setTemplateUses({});
    setDraft('');
    setError('');
  };
  const requestNewConversation=()=>{if(running||busy||uploading||uncertainSubmission||draft.trim()||attachments.length)setNewConfirm(true);else newConversation();};
  const toggleDebug=()=>setDebugOpen(open=>{if(!open&&!debugRunId){const latest=[...shownRuns].reverse().find(run=>run.side===debugSide);if(latest){setDebugRunId(latest.id);setDebugAttemptId('');}}return !open;});
  if (route === 'decision') {
    return (
      <div className="workarea" data-testid="workarea">
        <section className="workbench-main">
          <DecisionWorkbench
            topbar={{
              sidebarOpen: props.sidebarOpen,
              openSidebar: props.onOpenSidebar,
              environment: props.environment,
              mockEnabled: props.mockEnabled,
            }}
            modalities={props.modalities}
            deployments={deployments}
          />
        </section>
      </div>
    );
  }
  const operationModes: Operation[] = route === 'image' ? ['image', 'image-edit']
    : route === 'audio' ? ['tts', 'asr']
    : route === 'vector' ? ['embedding', 'rerank'] : [];

  return <section className="workbench-main playground-shell">
    <div className={`chat-page ${isMedia?'media-page':'conversation-page'} ${dual?'dual-mode':''}`} data-modality={route}>
    <ChatTopbar
      ref={debugTrigger}
      modalities={props.modalities}
      sidebarOpen={props.sidebarOpen}
      openSidebar={props.onOpenSidebar}
      environment={props.environment}
      mockEnabled={props.mockEnabled}
      dual={dual}
      toggleMode={next => {
        clearFailedChat();
        setDual(next);
        if (!next && debugSide === 'B') {
          setDebugSide('A');
          setDebugRunId('');
          setDebugAttemptId('');
        }
      }}
      running={running || busy || uploading || uncertainSubmission}
      debugOpen={debugOpen}
      toggleDebug={toggleDebug}
      newConversation={requestNewConversation}
      operationModes={operationModes.length > 0 && (
        <div className="segment" role="group" aria-label="操作类型">
          {operationModes.map(value => (
            <button key={value} type="button" className={operation === value ? 'active' : ''}
              aria-pressed={operation === value} disabled={busy || running || uploading || uncertainSubmission}
              onClick={() => switchOperation(value)}>{operationLabels[value]}</button>
          ))}
        </div>
      )}
      modelPickers={!isMedia && (
        <div className={`playground-pickers ${dual ? 'dual' : ''}`}>
          {modelPicker('A', dual)}
          {dual && modelPicker('B')}
        </div>
      )}
      saveExperiment={!isChat && (
        <Button disabled={!lastSubmission} onClick={() => {
          setExperimentName(lastSubmission?.input.input.slice(0, 50) ?? '');
          setSaveOpen(value => !value);
        }}><Save />保存实验</Button>
      )}
    />
    <div ref={workarea} className={`workarea ${debugOpen ? 'panel-open' : ''}`} data-testid="workarea" data-drawer={debugDrawer}>
    <div className="playground-canvas" inert={debugOpen && debugDrawer}>
    {replaySnapshot && <div className="inline-note">快照重放中，输入和参数已锁定。<Button variant="ghost" onClick={()=>setReplaySnapshot(undefined)}>改为新实验</Button></div>}
    {saveOpen && <form className="inline-form" onSubmit={async event=>{event.preventDefault();if(!lastSubmission)return;setSaveBusy(true);try{await post('/experiments',{name:experimentName,snapshot:lastSubmission.input,runIds:lastSubmission.runIds});notify('实验快照已保存，可从历史记录重放');setSaveOpen(false);}catch(err){notify(errorText(err));}finally{setSaveBusy(false);}}}><Input aria-label="实验名称" value={experimentName} required maxLength={120} onChange={event=>setExperimentName(event.target.value)} /><Button type="submit" variant="default" loading={saveBusy} loadingLabel="保存中…" disabled={saveBusy}>保存快照</Button><Button size="icon" aria-label="取消保存实验" onClick={()=>setSaveOpen(false)}><X /></Button></form>}
    {isMedia ? <div className={`media-studio media-split media-${route}`} data-operation={operation}>
      <form className="media-controls" onSubmit={event => { event.preventDefault(); void submit(); }}>
        <div className="media-control-fields">
          <div className="media-section-card">
            <div className="media-section-header">
              <span className="media-section-title"><Cpu />模型</span>
            </div>
            {modelPicker('A',false)}
          </div>
          {attachmentInput}
          {(attachmentsAllowed || attachments.length > 0) && <div className="media-section-card">
            <div className="media-section-header">
              <span className="media-section-title"><Paperclip />{operation==='asr'?'待识别音频':requiresFrame?'首帧图片':'参考图像'}</span>
            </div>
            {attachmentsAllowed && attachments.length < maxAttachments && <button type="button" className="media-upload" aria-busy={uploading} onClick={()=>fileRef.current?.click()} disabled={uploadDisabled}>
              <span className="media-upload-icon" aria-hidden="true"><Paperclip/></span>
              <span className="media-upload-copy">
                <span>{uploading?'正在上传…':operation==='asr'?'上传音频':requiresFrame?'上传首帧':'添加参考图'}</span>
                <small>{operation==='asr'?'MP3 / WAV / M4A':acceptsWebp?'PNG / JPEG / WebP':'PNG / JPEG'}</small>
              </span>
            </button>}
            {attachmentChips}
          </div>}
          {mediaParameters.length>0&&<div className="media-section-card">
            <div className="media-section-header">
              <span className="media-section-title"><SlidersHorizontal />生成参数</span>
            </div>
            {(route==='image'||route==='video')&&mediaParameters.includes('size')&&<Field label="画面比例">
              <div className="media-ratio-grid" role="group" aria-label="画面比例">
                {ratios.map(ratio=><button key={ratio.value||'auto'} type="button" className={`media-ratio-btn ${selectedRatio===ratio.value?'active':''}`} aria-pressed={selectedRatio===ratio.value} onClick={()=>setParameter('size',ratio.value||undefined)}><span className={`media-ratio-frame media-ratio-frame--${ratio.frame}`} aria-hidden="true"/><span>{ratio.label}</span></button>)}
              </div>
            </Field>}
            {mediaFields.length > 0 && <ParameterFields supported={mediaFields} value={parameters.A} change={next=>setParameters(previous=>({...previous,A:next}))}/>}
          </div>}
          <div className="media-section-card">
            <div className="media-section-header">
              <span className="media-section-title"><Sparkles />{operation==='asr'?'识别提示（可选）':operation==='tts'?'合成文本':'画面描述'}</span>
              {operation!=='asr'&&<Tooltip content="选择提示词模板"><Button type="button" size="icon" variant="ghost" aria-label="选择提示词" disabled={Boolean(replaySnapshot)} onClick={chooseTemplate}><TextQuote/></Button></Tooltip>}
            </div>
            <Textarea ref={inputRef} data-testid="chat-input" aria-label={operation==='asr'?'识别提示（可选）':'输入内容'} value={draft} readOnly={Boolean(replaySnapshot)} onChange={event=>setDraft(event.target.value)} rows={attachmentsAllowed ? 3 : 5}/>
            {mediaInspirations.length > 0 && !replaySnapshot && <div className="media-prompt-chips">
              {mediaInspirations.map(item => <button key={item.label} type="button" className="media-prompt-chip"
                disabled={shortcutBlocked} onClick={() => void submit(item.prompt)}
                title={pendingFiles ? '请先发送或移除附件' : (attachments.length ? '使用已选参考图发送「' : '直接发送「') + item.prompt + '」'}>
                {item.label}
              </button>)}
            </div>}
          </div>
        </div>
        <div className="media-run-bar">
          <ErrorMessage message={error}/>
          <Button className="full media-run" type="submit" variant="default" loading={mediaSubmitting} loadingLabel="提交中…"
            disabled={busy||running||uncertainSubmission||uploading||!deploymentA||(!draft.trim()&&operation!=='asr')} aria-label="运行">
            <ArrowUp />{operation==='asr'?'开始识别':operation==='tts'?'生成语音':operation==='video'?'生成视频':operation==='image-edit'?'开始编辑图像':'生成图像'}
          </Button>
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
          : <div className="chat-scroll" ref={scrollRef} data-testid="chat-scroll">
              <div className="conversation">
                {groups.map(group => (
                  <section className="turn" key={group[0].turnId}>
                    <UserMessage attachments={group[0].snapshot.attachments}>{group[0].snapshot.input}</UserMessage>
                    <div className="answer-scroll">
                      <div className={`answer-grid ${group.length===1?'single':''}`}>{group.map(run=><RunResult key={run.id} run={run} update={upsert} debug={openDebug} notify={notify} isAdmin={props.isAdmin} reconnecting={props.reconnecting.includes(run.id)} />)}</div>
                    </div>
                  </section>
                ))}
                {pendingTurns}
              </div>
            </div>)}
        {isEmptyConversation && <div className="chat-empty-header" data-testid="chat-scroll">
          <h1 className="chat-empty-title">{available.length ? '有什么可以帮你？' : isVision ? '暂无可用视觉模型' : '暂无可用模型'}</h1>
          {!available.length && <div className="chat-empty-cta"><Button variant="default" onClick={props.onConfigure}>配置模型</Button></div>}
        </div>}
        {failedChat && <div className="chat-send-failure">
          <span role="alert"><CircleAlert aria-hidden="true" />发送失败</span>
          <Button size="sm" disabled={busy || uploading || running || !deploymentA || (dual && !deploymentB)}
            onClick={() => void submit(undefined, failedChat)}>
            <RotateCcw aria-hidden="true" />重试
          </Button>
        </div>}
        <ErrorMessage message={error}/>
        {(available.length > 0 || !isEmptyConversation) && <div className="chat-composer-shell">
          <FloatingComposer ref={inputRef} value={draft} busy={busy} running={running} uploading={uploading} disabled={busy||running||uncertainSubmission||uploading||!deploymentA||!draft.trim()||(!ENABLE_VECTOR&&isVectorOperation(operation))} attachmentsAllowed={attachmentsAllowed} readOnly={Boolean(replaySnapshot) || uncertainSubmission} actionLabel={isChat?'发送':'运行'} placeholder={operation==='embedding'?'每行一条输入文本':operation==='rerank'?'输入重排查询':isVision?'添加图片，输入你的问题…':'给模型发送消息…'} fileInput={attachmentInput} attachmentChips={attachmentChips} onChange={setDraft} onUpload={()=>{fileRef.current?.click();}} onSubmit={()=>void submit()}>
            {operation==='rerank'&&<Field label="待重排文档（每行一条）"><Textarea aria-label="待重排文档" rows={3} value={documents} readOnly={Boolean(replaySnapshot)} onChange={event=>setDocuments(event.target.value)} placeholder="第一条候选文档\n第二条候选文档" required /></Field>}
          </FloatingComposer>
        </div>}
        {isEmptyConversation && isChat && available.length > 0 && !replaySnapshot && <div className="chat-empty-chips">
          {quickPrompts.map(text => <button key={text} type="button" disabled={shortcutBlocked}
            title={pendingFiles ? '请先发送或移除附件' : '直接发送这条消息'} onClick={() => void submit(text)}>{text}</button>)}
        </div>}
      </div>;
    })()}
    </div>
    {debugOpen && debugDrawer && <button type="button" className="playground-debug-backdrop" tabIndex={-1}
      aria-label="收起调试面板" onClick={closeDebug}/>}
    {submissionGuard}
    {templateTarget&&<PromptTemplatePickerDialog open onOpenChange={open=>{if(!open){setTemplateTarget(null);requestAnimationFrame(()=>inputRef.current?.focus());}}} currentValue={templateTarget==='input'?draft:parameters[templateTarget].system??''} selectionStart={selection.current.start} selectionEnd={selection.current.end} system={templateTarget!=='input'} onApply={(value,snapshot)=>{const key=templateTarget==='input'?draftKey:`system${templateTarget}`;setTemplateUses(previous=>({...previous,[key]:snapshot}));if(templateTarget==='input')setDraft(value);else{setParameters(previous=>({...previous,[templateTarget]:{...previous[templateTarget],system:value}}));setParameterSettings(previous=>({...previous,[templateTarget]:{...previous[templateTarget],system:{mode:'custom',value}}}));}setTemplateTarget(null);requestAnimationFrame(()=>{if(key===draftKey)inputRef.current?.focus();else document.querySelector<HTMLTextAreaElement>('[aria-label="系统提示词"]')?.focus();});}}/>}
    <DebugPanel dual={dual} modelNames={{ A: deploymentA?.name ?? '', B: deploymentB?.name ?? '' }}
      key={debugSide + ':' + (selectedDeployment?.id ?? '') + ':' + operation} onSystemTemplate={()=>setTemplateTarget(debugSide)} open={debugOpen} side={debugSide} tab={debugTab} operation={operation} deployment={selectedDeployment} parameterSettings={parameterSettings[debugSide]} selectedRun={selectedRun} selectedAttempt={selectedAttempt} candidates={debugCandidates} onClose={closeDebug} onSide={side=>{const current=debugRunId?runs.find(run=>run.id===debugRunId):undefined;const paired=current?runs.find(run=>run.turnId===current.turnId&&run.side===side):undefined;const latest=[...shownRuns].reverse().find(run=>run.side===side);setDebugSide(side);setDebugRunId(paired?.id??latest?.id??'');setDebugAttemptId('');}} onTab={setDebugTab} onParameters={next=>{setParameters(previous=>({...previous,[debugSide]:next}));if(!next.system)setTemplateUses(previous=>{const copy={...previous};delete copy[`system${debugSide}`];return copy;});}} onParameterSettings={next=>setParameterSettings(previous=>({...previous,[debugSide]:next}))} onRun={id=>{setDebugRunId(id);setDebugAttemptId('');}} onAttempt={setDebugAttemptId} notify={notify}/>
    </div>
    <Dialog open={newConfirm} onOpenChange={setNewConfirm}><DialogContent><DialogTitle>新建对话？</DialogTitle><DialogDescription>{uncertainSubmission?'原提交结果仍未知，请先记录消息上的请求编号并在模型记录核对。新对话不会重发原请求；当前输入与附件选择将清空。':'未发送的内容和附件将清空。正在运行的请求会继续。'}</DialogDescription><div className="dialog-actions"><Button onClick={()=>setNewConfirm(false)}>取消</Button><Button variant="default" disabled={busy} onClick={()=>{newConversation();setNewConfirm(false);}}>确认新建</Button></div></DialogContent></Dialog>
    </div>
  </section>;
}
