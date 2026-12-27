import {useEffect, useRef, useState} from 'react';
import {useQuery, useQueryClient} from '@tanstack/react-query';
import type {
  SkillBuilderReply, SkillBuilderRequest, SkillDecision, SkillDocument, SkillDraftMode, SkillDraftSaved,
  SkillMaterial, SkillPublication, SkillValidation, SkillWorkspaceDetail,
} from '@agent-studio/contracts/skill-workspace';
import {api, ApiError, type Actor} from '@/shared/api/client';
import {clientUuid} from '@/shared/lib/uuid';
import {sessionsPath, type SessionIndex} from '@/features/studio/builder/session';
import {draftDocument} from '../lib/skillFiles';
import {getSkill, publishSkill, saveSkill, validateSkill} from '../api/skillApi';
import type {LiveUpdate} from './skillStream';
import * as service from './service';

export type CreationTurn = Omit<SkillBuilderReply,'document'|'pendingDocument'> & {
  input: string;
  materials: string[];
  changedFields: string[];
  changedFiles: {path:string; created:boolean; needsReview:boolean}[];
};
type InFlight = LiveUpdate & {failed?:boolean; input:string; materials:string[]; key:string};
type Review = {key:string; mode:SkillDraftMode; document:SkillDocument};
type Action = 'generate'|'decide'|'save'|'publish'|'validate'|'read';
type Operation = {
  action: Action;
  key: string;
  submit: (signal: AbortSignal) => Promise<void>;
  lookup?: (signal: AbortSignal) => Promise<void>;
};

export function useSkillBuilder() {
  const client = useQueryClient();
  const actor = client.getQueryData<Actor>(['actor']);
  const index = useQuery({
    queryKey: ['agent-builder', 'sessions', actor?.userId, actor?.workspaceId],
    queryFn: ({signal}) => api<SessionIndex>(sessionsPath + '?includeHistory=false', {signal}), retry: false,
  });
  const [selectedModel, selectModel] = useState('');
  const [selectedMode, selectMode] = useState<SkillDraftMode>();
  const mode = selectedMode ?? index.data?.preference ?? 'smart';
  const [review, setReview] = useState<Review>();
  const models = index.data?.models ?? [];
  const selection = selectedModel || index.data?.defaultDeploymentId || (models.length === 1 ? models[0].id : '');
  const modelId = models.some(m => m.id === selection) ? selection : '';
  const [input, setInput] = useState('');
  const [materials, setMaterials] = useState<SkillMaterial[]>([]);
  const [turns, setTurns] = useState<CreationTurn[]>([]);
  const conversation = useRef<{modelId: string; id: string} | null>(null);
  const [started, setStarted] = useState(false);
  const [live, setLive] = useState<InFlight>();
  const [base, setBase] = useState<SkillWorkspaceDetail>();
  const [proposal, propose] = useState<SkillDocument>();
  const [validation, setValidation] = useState<SkillValidation>();
  const [busy, setBusy] = useState<Action>();
  const active = useRef<AbortController | null>(null);
  const [pending, setPending] = useState<Operation>();
  const [error, setError] = useState('');
  const [notice, setNotice] = useState('');
  const [reload, setReload] = useState('');
  const [publishOpen, setPublishOpen] = useState(false);
  const [reading, setReading] = useState(false);
  const [mobileView, setMobileView] = useState<'chat'|'preview'>('chat');
  const doc = proposal ?? base;
  const blocked = !!(busy || pending || reading || reload);
  const locked = blocked || !!review;
  const dirty = !!review || !!proposal || !!pending || !!busy || reading ||
    !!input.trim() || !!materials.length || (!base && !!turns.length);
  const saved = !!base && !proposal && base.draftRevision !== '0' && !reload;
  const canPublish = saved && base.status !== 'published' && validation?.valid !== false;

  useEffect(() => () => active.current?.abort(), []);

  // Only the original request can be reconciled. No implicit retry on an unknown delivery.
  async function execute(op: Operation, checking = false) {
    if (active.current || (!checking && pending)) return;
    const controller = new AbortController();
    active.current = controller;
    setBusy(op.action);
    setError('');
    setNotice('');
    try {
      await (checking ? op.lookup! : op.submit)(controller.signal);
      if (!controller.signal.aborted) setPending(undefined);
    } catch (cause) {
      if (controller.signal.aborted) return;
      const unknown = op.lookup && (service.uncertain(cause) || (checking &&
        (!(cause instanceof ApiError) || [401, 403, 404].includes(cause.status))));
      setError(service.messageFor(cause));
      setPending(unknown ? op : undefined);
      if (op.action === 'generate') {
        // Keep the observed steps for diagnosis. A failed preview never joins conversation history.
        setLive(current => {
          if (!current || current.key !== op.key) return current;
          if (unknown) return {...current, preview:undefined};
          return current.records.length ? {...current, failed:true, preview:undefined, reply:''} : undefined;
        });
      }
    } finally {
      active.current = null;
      if (!controller.signal.aborted) setBusy(undefined);
    }
  }

  function loadDetail(detail: SkillWorkspaceDetail) {
    setBase(detail);
    propose(undefined);
    setValidation(undefined);
    setReload('');
  }

  function open(id: string) {
    if (review) return;
    void execute({action: 'read', key: '', submit: async signal => {
      const detail = await getSkill(id, signal);
      if (signal.aborted) return;
      if (!detail.canEdit || detail.id !== id) throw new Error('当前 Skill 不可编辑。');
      loadDetail(detail);
    }});
  }

  function applyDocument(document: SkillDocument) {
    const next = draftDocument(document);
    const changed = !base || JSON.stringify(next) !== JSON.stringify(draftDocument(base));
    propose(changed ? next : undefined);
    setValidation(undefined);
  }

  const shortcutBlocked = locked || !modelId || index.isError || materials.length > 0;
  function send(shortcut?: string) {
    if (active.current || locked || !modelId || index.isError || (shortcut !== undefined && materials.length)) return;
    const goal = shortcut?.trim() ?? (input.trim() || (materials.length ? (doc ? '根据物料优化当前 Skill。' : '根据物料创建一个可复用的 Skill。') : ''));
    if (!goal) return;
    // This hook belongs to one keyed editor. Model changes open a new chat,
    // while each turn still owns its own receipt, files and idempotency key.
    if (conversation.current?.modelId !== modelId) {
      if (!globalThis.crypto?.getRandomValues) {
        setError('浏览器无法生成安全的会话标识。');
        return;
      }
      conversation.current = {modelId,id:clientUuid()};
    }
    const key = clientUuid();
    const request: SkillBuilderRequest = {
      mode, deploymentId: modelId, conversationId: conversation.current.id, input: goal, materials,
      ...(base ? {source: {id: base.id, contentDigest: base.contentDigest}} : {}),
      ...(proposal ? {draft: draftDocument(proposal)} : {}),
    };
    // Enter the conversation synchronously, even before the server accepts the command.
    const names = materials.map(item => item.name);
    setStarted(true);
    setMobileView('chat');
    setLive({input: goal, materials:names, key, reply:'', records:[]});
    function receive(result: SkillBuilderReply, signal: AbortSignal) {
      if (signal.aborted) return;
      if (result.requestKey !== key || result.mode !== mode || !result.state)
        throw new Error('生成回执与草稿修改方式不匹配。');
      const {document, pendingDocument, ...receipt} = result;
      const candidate = pendingDocument ?? document;
      const prior = new Map(doc?.files.map(file => [file.path, file.contentBase64]));
      const accepted = new Map((document ?? doc)?.files.map(file => [file.path, file.contentBase64]));
      const changedFiles = (candidate?.files ?? [])
        .filter(file => prior.get(file.path) !== file.contentBase64)
        .map(file => ({path:file.path, created:!prior.has(file.path),
          needsReview:!!pendingDocument && accepted.get(file.path) !== file.contentBase64}));
      const changedFields: string[] = [];
      if (candidate) {
        if (candidate.name !== doc?.name) changedFields.push('名称 → ' + candidate.name);
        if (candidate.description !== doc?.description) changedFields.push('更新摘要');
        setMobileView('preview');
      }
      if (document) applyDocument(document);
      if (pendingDocument) setReview({key, mode, document:pendingDocument});
      selectMode(mode);
      void client.invalidateQueries({queryKey:['agent-builder','sessions',actor?.userId,actor?.workspaceId], refetchType:'none'});
      setTurns(t => [...t, {...receipt, input:goal, materials:names, changedFields, changedFiles}]);
      setLive(undefined);
      // The runtime already has the reviewed material for this conversation.
      // Keep it editable while delivery is uncertain, or if an older server closed the chat.
      if (receipt.records.some(record => record.step === 'session_retained')) setMaterials([]);
      if (shortcut === undefined) setInput('');
    }
    void execute({action: 'generate', key,
      submit: async signal => receive(await service.generate(key, request, signal, progress => {
        if (!signal.aborted) setLive(current => current?.key === key ? {...current, ...progress} : current);
      }), signal),
      lookup: async signal => receive(await service.generationResult(key, signal), signal),
    });
  }

  function decide(action: SkillDecision) {
    if (!review || blocked) return;
    const {key, mode} = review;
    function receive(result: SkillBuilderReply, signal: AbortSignal) {
      if (signal.aborted) return;
      if (result.requestKey !== key || result.mode !== mode ||
          !['pending', 'approved', 'rejected'].includes(result.state ?? ''))
        throw new Error('确认回执与本轮修改不匹配。');
      if (result.state === 'pending') return;
      if (result.document) applyDocument(result.document);
      else if (!doc) setMobileView('chat');
      setTurns(turns => turns.map(turn => turn.requestKey !== key ? turn : {
        ...turn, state:result.state,
        changedFields:result.state === 'rejected' && mode === 'step' ? [] : turn.changedFields,
        changedFiles:turn.changedFiles.filter(file => result.state !== 'rejected' || !file.needsReview),
      }));
      setReview(undefined);
    }
    const lookup = async (signal: AbortSignal) => receive(await service.generationResult(key, signal), signal);
    void execute({action:'decide', key, lookup, submit: async signal => {
      try {
        receive(await service.decide(key, action, signal), signal);
      } catch (cause) {
        if (!(cause instanceof ApiError) || cause.code !== 'IDEMPOTENCY_CONFLICT') throw cause;
        await lookup(signal);
      }
    }});
  }

  async function check(current: SkillWorkspaceDetail, signal: AbortSignal) {
    const result = await validateSkill(current.id, current.contentDigest, signal);
    if (signal.aborted) return;
    if (result.contentDigest !== current.contentDigest) throw new Error('检查结果已过期。');
    setValidation(result);
  }

  async function sync(result: SkillDraftSaved | SkillPublication, signal: AbortSignal) {
    if (signal.aborted) return;
    if (!result.id || (base && result.id !== base.id) || !result.draftRevision || !result.contentDigest ||
        ('version' in result && result.contentDigest !== base?.contentDigest)) throw new Error('工作区回执不匹配。');
    const published = 'version' in result;
    const message = published ? '已发布 v' + result.version + '，已有 Agent 仍使用原版本。' : '草稿已保存，尚未发布。';
    setNotice(message);
    setPublishOpen(false);
    setReload(result.id);
    void client.invalidateQueries({queryKey: ['skill-workspaces']});
    void client.invalidateQueries({queryKey: ['skill-workspace', result.id]});
    if (published) {
      void client.invalidateQueries({queryKey: ['skill-history', result.id]});
      void client.invalidateQueries({queryKey: ['agent-resources']});
    }
    // A failed read after a confirmed mutation must never re-enable the same create or publish.
    try {
      const detail = await getSkill(result.id, signal);
      if (signal.aborted) return;
      if (detail.id !== result.id || detail.draftRevision !== result.draftRevision
        || detail.contentDigest !== result.contentDigest) throw new Error('工作区出现更新，请重新读取。');
      loadDetail(detail);
      if (!published) await check(detail, signal);
    } catch (cause) {
      if (!signal.aborted) setError('操作已完成，后续读取或检查失败。' + service.messageFor(cause));
    }
  }

  function save() {
    if (locked || !proposal) return;
    const id = base?.id ?? '', key = clientUuid();
    const document = draftDocument(proposal);
    void execute({action: 'save', key,
      submit: async signal => sync(await saveSkill(id, document, base?.draftRevision ?? '0', key,
        base?.basePublishedRevision), signal),
      lookup: async signal => sync(await service.workspaceResult<SkillDraftSaved>(key, id ? 'save' : 'create', id, signal), signal),
    });
  }
  function publish() {
    if (locked || !canPublish || !base || !publishOpen) return;
    const key = clientUuid();
    setPublishOpen(false);
    void execute({action: 'publish', key,
      submit: async signal => sync(await publishSkill(base.id, base.draftRevision, base.contentDigest, key), signal),
      lookup: async signal => sync(await service.workspaceResult<SkillPublication>(key, 'publish', base.id, signal), signal),
    });
  }
  return {
    started, live, base, proposal, doc, canPublish, locked, dirty, busy, pending, error, notice, reload,
    mode, selectMode, review, decide, blocked,
    index, models, modelId, selectModel, input, setInput, turns, materials, setMaterials, reading, setReading,
    validation, open, send, shortcutBlocked, save, publish, publishOpen, setPublishOpen,
    mobileView, setMobileView,
    reconcile: () => pending && void execute(pending, true),
    validate: () => !locked && saved && void execute({
      action: 'validate', key: '', submit: signal => check(base, signal),
    }),
  };
}

export type SkillBuilder = ReturnType<typeof useSkillBuilder>;
