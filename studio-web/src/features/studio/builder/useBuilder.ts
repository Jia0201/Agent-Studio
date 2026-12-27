import { useEffect, useRef, useState } from 'react';
import { useQueryClient } from '@tanstack/react-query';
import { api, ApiError, type Actor } from '@/shared/api/client';
import { clientUuid } from '@/shared/lib/uuid';
import { useSessionFiles } from '@/shared/ui/SessionFiles';
import { controlledSessionMode } from '@agent-studio/contracts/legacy/agent/sandbox';
import { commitStudioLocation, currentPathname, currentSearchParams, HOME_HREF } from '@/router';
import { creationExecution, initialExecution } from '@/features/agents/creation/execution';
import {
  builderError, builderExecutionError, changedFields, checkSessionIdentity, draftChanged, emptyDraft, needsVerification,
  dispatchKey, followBuilder, sessionPath, submitCommand,
  type BuilderRecord, type Command, type Draft, type Mode, type Session,
} from './session';
import { useBuilderIndex } from './useBuilderIndex';
import { checkedReceipt, deliveryUnknown, type DraftProgress } from './replyStream';
import { useBuilderQueue, type Message } from './useBuilderQueue';

type Request = {
  action: Command['action']; id: string; key: string; builderDeploymentId?: string; submitted?: Draft; messageId?: string; unacknowledged?: boolean;
};
type Active = { action: Command['action']|'read'; messageId?: string; input?: string; reply?: string; draftProgress?: DraftProgress; records?: BuilderRecord[]; starting?: Session; background?: boolean; admitting?: boolean };
const syncDelay = 750;
const changes = (session?: Session, draft?: Draft) =>
  session && draft && changedFields(session.draft, draft).length ? draft : undefined;

function setLocation(id?: string) {
  if (currentPathname() !== HOME_HREF) return;
  const params = currentSearchParams();
  if (id) params.set('builder', id);
  else params.delete('builder');
  commitStudioLocation(HOME_HREF + (params.size ? '?' + params : ''), true);
}

export function useBuilder(active: boolean, initialSession?: Session) {
  const client = useQueryClient();
  const actor = client.getQueryData<Actor>(['actor']);
  const index = useBuilderIndex(active, actor);
  const [selectedMode, selectMode] = useState<Mode>();
  const [selectedModel, selectModel] = useState<string>();
  const [current, setCurrent] = useState(initialSession);
  const [busy, setBusy] = useState<Active>();
  const [failedStart, setFailedStart] = useState<string>();
  const sessionId = busy?.starting?.id ?? current?.id;
  const [recheck, setRecheck] = useState(false);
  const [paused, pauseQueue] = useState<Request>();
  const restored = useRef<string | undefined>(undefined);
  const files = useSessionFiles(active && controlledSessionMode(index.data?.sandboxMode)
    ? JSON.stringify([actor?.workspaceId, actor?.userId, sessionId]) : null, true);
  const [edited, showEdit] = useState<Draft>();
  // The editor stays interactive while a background edit is in flight. Store the
  // latest immutable snapshot synchronously, including edits that undo typing.
  const latest = useRef<Draft | undefined>(undefined);
  const editing = useRef<Promise<Session | undefined> | null>(null);
  const waiting = useRef(false);
  const [queued, setQueued] = useState(false);
  const [syncPaused, pauseSync] = useState(false);
  function setEdited(next?: Draft) {
    latest.current = next;
    showEdit(next);
    pauseSync(false);
  }
  const [inputs, setInputs] = useState<Record<string, string>>({});
  const [error, setError] = useState('');
  const [errorSource, setErrorSource] = useState<'chat' | 'editor'>('chat');
  const [unknown, setUnknown] = useState<Request>();
  const [unresolved, setUnresolved] = useState(false);
  const [conflict, setConflict] = useState<Session>();
  const [failedRead, setFailedRead] = useState<string>();
  const inflight = useRef<AbortController | null>(null);
  const preference = selectedMode ?? index.data?.preference ?? 'smart';
  const choices = index.data?.models ?? [];
  const selection = selectedModel ?? index.data?.defaultDeploymentId ?? (choices.length === 1 ? choices[0].id : '');
  const modelId = choices.some(m => m.id === selection) ? selection : '';
  const loadingDefault = index.isFetching && !current;
  const local = changes(current, edited);
  const session = busy?.starting ?? (current && local ? { ...current, draft: local } : current);
  const { outbox, running, writing, mutation, retryWrite, persist, drop, append, restore, resetQueue, retry } =
    useBuilderQueue(current?.builderDeploymentId, ({ session, key, body }, snapshot) => {
      if (!paused && !unknown) setError('');
      if (body.action === 'remove') {
        if (head?.id === key && head.first) {
          setCurrent(undefined);
          setLocation();
          void index.refetch();
        }
        return;
      }
      if (snapshot) {
        if (local || busy || editing.current) setRecheck(true);
        else receive(snapshot);
      }
      if (body.action === 'retry') {
        pauseQueue(undefined);
        return;
      }
      if (!snapshot && body.action === 'start') {
        selectModel(undefined);
        setCurrent({ id: session, revision: 0, mode: body.mode, builderDeploymentId: body.builderDeploymentId,
          turns: [], draft: emptyDraft() });
        setLocation(session);
      }
      setInput('', body.action === 'start' ? '' : session);
      files.clearSubmitted();
    }, cause => {
      setErrorSource('chat');
      setError(builderError(cause));
      if (current && !busy && !local && cause instanceof ApiError &&
          ['BUILDER_QUEUE_CHANGED', 'BUILDER_OPERATION_IN_PROGRESS'].includes(cause.code ?? cause.message)) {
        setRecheck(true);
      }
    });
  const locked = queued || (!!busy && !busy.background) || !!unknown || !!conflict || !!running || recheck;
  const input = inputs[sessionId ?? ''] ?? '';
  const setInput = (value: string, id = sessionId ?? '') => setInputs(values => ({ ...values, [id]: value }));
  const head = outbox[0];
  const durable = !!index.data?.persistentQueue || !!current?.queue || !!head?.stored;
  const remote = running && outbox.find(item => dispatchKey(item.id) === running);
  const queueReadFailed = !!failedRead && failedRead === current?.id && (!!running || recheck);
  const failed = head?.failed;
  const canLeave = !busy?.admitting && !writing && !retryWrite && (!locked || (durable && (!!busy?.messageId || !!running || queueReadFailed) && !local))
    && (!outbox.length || durable);
  function removeMessage(id: string) {
    const item = outbox.find(row=>row.id===id);
    if (item?.stored) return persist(item.sessionId,id,{action:'remove'});
    drop(id);
  }
  function start(input: string) {
    const body = {action:'start' as const,input,mode:preference,builderDeploymentId:modelId,...files.payload};
    if (!durable) return submit(body);
    if (!locked && !loadingDefault && !index.isError && modelId) return submit(body, false, clientUuid());
  }
  function message(text: string) {
    if (!sessionId || (locked && !busy?.input && !remote) || files.reading || !text.trim()) return;
    const item: Message = {id:clientUuid(), sessionId, command:{action:'message',input:text,...files.payload}};
    if (durable) {
      if (busy?.admitting || writing || retryWrite || mutation.current) return;
      if (!locked && !busy && !head && !current?.pending && !editing.current && !paused)
        return submit(item.command, false, item.id);
      return persist(sessionId,item.id,item.command);
    }
    append(item);
    setInput('');
    files.clearSubmitted();
  }

  function begin(activity: Active) {
    const controller = new AbortController();
    inflight.current = controller;
    setBusy(activity);
    setError('');
    setUnresolved(false);
    setFailedRead(undefined);
    return controller.signal;
  }
  function finish(signal: AbortSignal) {
    if (signal.aborted) return;
    inflight.current = null;
    setBusy(undefined);
  }
  function receive(result: Session, request?: Request) {
    setCurrent(result);
    if (result.queue) {
      restore(result.id, result.queue);
      pauseQueue(undefined);
      setRecheck(false);
    }
    const newerEdit = request?.action === 'edit' && latest.current !== request.submitted;
    if (newerEdit) pauseSync(false);
    else if (request?.action !== 'mode') setEdited(undefined);
    if (request?.action === 'start') {
      setInput('', '');
      setFailedStart(undefined);
    }
    if (request?.messageId) {
      drop(request.messageId);
      if (restored.current === request.messageId) setInput('', request.id);
      restored.current = undefined;
    }
    if (request) pauseQueue(reason => reason?.key === request.key ? undefined : reason);
    if (request?.action === 'start' || request?.action === 'mode') selectMode(result.mode);
    if (result.id !== current?.id) {
      selectModel(undefined);
      setLocation(result.id);
    }
    if (request?.action === 'save' || (!request && result.application && !result.queue?.runningKey)) {
      for (const key of ['agent-applications', 'studio-overview', 'agent-application']) {
        void client.invalidateQueries({ queryKey: [key] });
      }
    }
  }

  async function submit(command: Command, background = false, messageId?: string) {
    if (locked || waiting.current || (inflight.current && !editing.current)) return;
    // Only a fresh idle message carries its payload. A restored head is always claimed by ID.
    const enqueue = durable && messageId && !head && (command.action === 'start' || command.action === 'message')
      ? command : undefined;
    let base = current;
    // A user action takes priority over the debounce timer. If an edit has
    // already gone out, wait for its exact revision before issuing that action.
    if (editing.current) {
      if (background) return;
      waiting.current = true;
      setQueued(true);
      try {
        base = await editing.current;
        if (!base || base.id !== current?.id) return;
      } finally {
        waiting.current = false;
        setQueued(false);
      }
    }
    if (inflight.current || (command.action === 'start' ? base || !modelId || loadingDefault || index.isError : !base)) return;
    if (base?.pending && command.action !== 'approve' && command.action !== 'reject') return;
    const draft = changes(base, latest.current);
    if (command.action === 'edit') {
      if (!draft) return base;
      command = {action: 'edit', draft};
    }
    if (command.action === 'message' || command.action === 'save') command = {...command, draft};
    if (command.action === 'undo' && draft) return;
    if (command.action === 'mode' && command.mode === base?.mode) return;
    if (command.action === 'save') {
      const value = draft ?? base?.draft;
      if (!base || !value || (!value.deploymentId && index.data?.sandboxMode !== 'execution')
        || !value.name.trim() || !draftChanged({...base, draft: value})
        || builderExecutionError(value, index.data?.sandboxMode, index.data?.models, index.data?.defaultDeploymentId)) return;
      if (!base.application && !value.execution)
        command = {...command, draft: {...value, execution:initialExecution()}};
    }
    if ('draft' in command && command.draft?.execution) {
      if (builderExecutionError(command.draft, index.data?.sandboxMode, index.data?.models, index.data?.defaultDeploymentId)) return;
      const execution = creationExecution(command.draft.execution, {allowSupervisorMembers:true});
      command = { ...command, draft: {...command.draft, execution} };
    }
    const id = base?.id ?? failedStart ?? clientUuid();
    const key = messageId && (enqueue || head?.stored) ? dispatchKey(messageId) : clientUuid();
    const builderDeploymentId = command.action === 'start' ? command.builderDeploymentId : base?.builderDeploymentId;
    const request: Request = { action:command.action, id, key, builderDeploymentId, submitted: draft, messageId };
    const starting: Session | undefined = command.action === 'start' ? {
      id, revision: 0, mode: command.mode, builderDeploymentId: command.builderDeploymentId,
      turns: [], draft: emptyDraft(),
    } : undefined;
    const signal = begin({
      background, action: command.action, messageId, input: 'input' in command ? command.input : undefined,
      starting, admitting: !!enqueue,
    });
    let admitted = false;
    function accept() {
      if (!enqueue || admitted) return;
      admitted = true;
      if (starting) {
        setCurrent(starting);
        selectModel(undefined);
        setLocation(id);
      }
      setInput('', starting ? '' : id);
      files.clearSubmitted();
      setBusy(activity => activity && {...activity, admitting:false});
    }
    try {
      const result = await submitCommand(id, base?.revision ?? 0, key, command, signal, reply => {
        if (!signal.aborted && inflight.current?.signal === signal)
          setBusy(activity => activity && {...activity, reply});
      }, record => {
        if (signal.aborted || inflight.current?.signal !== signal) return;
        if (record.step === 'accepted') accept();
        setBusy(activity => activity && {...activity, records:[...(activity.records ?? []), record]});
      }, enqueue, draftProgress => {
        if (!signal.aborted && inflight.current?.signal === signal)
          setBusy(activity => activity && {...activity, draftProgress});
      });
      if (signal.aborted) return;
      checkSessionIdentity(result, id, builderDeploymentId);
      if (result.revision !== (base?.revision ?? 0) + 1
          || (result.lastRequestKey && result.lastRequestKey !== key)) deliveryUnknown();
      accept();
      receive(result, request);
      return result;
    } catch (cause) {
      if (signal.aborted) return;
      if (command.action === 'start') setFailedStart(id);
      pauseQueue({...request, unacknowledged: !!enqueue && !admitted});
      if (draft || command.action === 'edit') pauseSync(true);
      if (enqueue && (admitted || needsVerification(cause))) {
        if (starting && !admitted) {
          setCurrent(starting);
          setLocation(id);
        }
        setRecheck(true);
      } else if (messageId && head?.stored) setRecheck(true);
      else if (needsVerification(cause)) setUnknown(request);
      if (cause instanceof ApiError && [cause.code, cause.message].includes('BUILDER_MODEL_UNAVAILABLE')) {
        void client.invalidateQueries({ queryKey: ['deployments'] });
        void index.refetch();
      }
      setErrorSource(command.action === 'edit' || command.action === 'save' ? 'editor' : 'chat');
      setError(builderError(cause));
    } finally {
      finish(signal);
    }
  }

  useEffect(() => {
    if (!active || !local || current?.pending || busy || locked || syncPaused ||
      builderExecutionError(local, index.data?.sandboxMode, index.data?.models, index.data?.defaultDeploymentId) || local.systemPrompt.length > 32000) return;
    const timer = window.setTimeout(() => {
      if (inflight.current || waiting.current || latest.current !== local) return;
      const operation = submit({action: 'edit', draft: local}, true);
      editing.current = operation;
      void operation.finally(() => {
        if (editing.current === operation) editing.current = null;
      });
    }, syncDelay);
    return () => window.clearTimeout(timer);
  }, [active, local, current, busy, locked, syncPaused, index.data?.sandboxMode]);

  // A timeout can occur after a successful write. Only the exact request key proves completion.
  async function read(id: string, check?: Request) {
    if (inflight.current) return;
    const signal = begin({ action: 'read' });
    try {
      const result = await api<Session>(sessionPath(id), { signal });
      if (signal.aborted) return;
      checkSessionIdentity(result, id, check?.builderDeploymentId ?? (current?.id === id ? current.builderDeploymentId : undefined));
      if (check && result.lastRequestKey !== check.key) {
        if (result.revision === current?.revision) {
          setUnresolved(true);
          setErrorSource('chat');
          setError('会话中尚未查到本次操作的结果，可能仍在处理。');
          return;
        }
        if (local && result.revision !== current?.revision) {
          setConflict(result);
        } else {
          receive(result);
          setErrorSource('chat');
          setError('未能确认刚才的操作。已读取最新会话，请核对内容后再决定是否提交。');
        }
      } else {
        if (check?.action === 'start' || check?.action === 'message') checkedReceipt(result);
        receive(result, check);
      }
      setUnknown(undefined);
    } catch (cause) {
      if (signal.aborted) return;
      setErrorSource('chat');
      setError(builderError(cause));
      if (!check) setFailedRead(id);
      if (check) {
        setUnresolved(true);
        if (cause instanceof ApiError && cause.status === 404) {
          setError('尚未查到会话结果，可能仍在处理。');
          void index.refetch();
        }
      }
    } finally {
      finish(signal);
    }
  }

  const routeId = currentPathname() === HOME_HREF ? currentSearchParams().get('builder') : null;
  function detach() {
    mutation.current = undefined;
    inflight.current?.abort();
    inflight.current = null;
    editing.current = null;
  }
  useEffect(() => detach, []);
  useEffect(() => {
    // Attaching the newly committed ID to the URL must not cancel its live stream.
    if (routeId && busy?.starting?.id === routeId && current?.id === routeId) return;
    detach();
    // Browser history can bypass the workspace buttons. A new conversation must
    // never inherit unsent files or an unfinished request from a previous one.
    if ((routeId && routeId !== current?.id) || (!routeId && current && !initialSession)) {
      resetQueue();
      setRecheck(false);
      setCurrent(undefined);
      setEdited(undefined);
      setUnknown(undefined);
      setConflict(undefined);
      setFailedStart(undefined);
      pauseQueue(undefined);
      restored.current = undefined;
    }
    if (routeId && routeId !== current?.id) {
      if (/^[a-zA-Z0-9_-]{1,64}$/.test(routeId)) void read(routeId);
      else setError('会话编号无效，请检查会话链接。');
    }
    if (!routeId && current && !initialSession && currentPathname() === HOME_HREF) {
      setBusy(undefined);
      setError('');
      setFailedRead(undefined);
    }
  }, [routeId]);

  // One snapshot reconciles an uncertain request. Follow an active lease on the stream lane.
  useEffect(() => {
    if (!active || !current || (!running && !recheck) || queueReadFailed || writing || busy || conflict || unknown
        || current.id !== (routeId ?? initialSession?.id)) return;
    const controller = new AbortController();
    async function reconcile(current: Session) {
      try {
        const result = running
          ? await followBuilder(current.id, running, controller.signal)
          : await api<Session>(sessionPath(current.id), {signal:controller.signal});
        if (controller.signal.aborted || mutation.current) return;
        checkSessionIdentity(result, current.id, current.builderDeploymentId);
        if (!result.queue) deliveryUnknown();
        // Validate the receipt before even offering a newer snapshot for conflict resolution.
        const completed = result.lastRequestKey;
        const generated = remote || result.turns.length > current.turns.length;
        if (completed && ((generated && completed === running) || (paused?.messageId && completed === paused.key)))
          checkedReceipt(result);
        if (local && current.revision !== result.revision && result.lastRequestKey !== paused?.key) {
          setConflict(result);
          return;
        }
        const stillQueued = paused?.messageId && result.queue.items[0]?.id === paused.messageId
          && result.queue.items[0].state === 'queued' && !result.queue.runningKey;
        if (paused?.unacknowledged && (completed === paused.key || result.queue.items.some(item => item.id === paused.messageId))) {
          setInput('', paused.action === 'start' ? '' : current.id);
          files.clearSubmitted();
        }
        receive(result);
        if (local && current.revision === result.revision) setEdited(local);
        if (stillQueued) pauseQueue(paused);
        else setError('');
        setFailedRead(undefined);
      } catch (cause) {
        if (controller.signal.aborted) return;
        setErrorSource('chat');
        setError(builderError(cause));
        // Keep the original lease and dispatch key for manual verification. Never reopen as a fresh read.
        setFailedRead(current.id);
      }
    }
    void reconcile(current);
    return () => controller.abort();
  }, [active,current,running,remote,recheck,queueReadFailed,writing,busy,conflict,unknown,routeId,paused]);

  // Hold the head until a matching receipt arrives. Never capture a draft or
  // revision on enqueue: each turn starts from the preceding committed state.
  useEffect(() => {
    if (!head) {
      if (paused && !recheck) pauseQueue(undefined);
      return;
    }
    if (!active || busy || inflight.current || waiting.current || writing || retryWrite || failedRead || failed) return;
    if (paused) {
      // With no later input, keep the existing editable retry UX for a failed send.
      if (!head.stored && head.sessionId === current?.id && outbox.length === 1 && !input && !head.command.attachments?.length
          && !files.files.length && !files.reading && (paused.messageId === head.id || paused.action === 'edit')) {
        restored.current = head.id;
        setInput(head.command.input);
        removeMessage(head.id);
      }
      return;
    }
    if (locked || !current || current.pending || current.id !== head.sessionId || (routeId ?? initialSession?.id) !== current.id) return;
    if (local && (local.systemPrompt.length > 32000 || builderExecutionError(local,index.data?.sandboxMode,index.data?.models, index.data?.defaultDeploymentId))) return;
    void submit(head.command, false, head.id);
  }, [active, head, current, busy, locked, paused, routeId, initialSession?.id, local, index.data, outbox.length, writing, retryWrite, failedRead]);

  async function openSession(id: string) {
    if (canLeave && durable && !local && !editing.current && (!failedRead || queueReadFailed)) {
      if (!id) void index.refetch();
      setLocation(id);
      // Also cause a render when the parent doesn't subscribe to replaceState.
      setBusy(undefined);
      setCurrent(undefined);
      resetQueue();
      setFailedRead(undefined);
      setRecheck(false);
      pauseQueue(undefined);
      setError('');
      return;
    }
    if (locked || waiting.current || (inflight.current && !editing.current)) return;
    if (current && (local || editing.current) && !await submit({ action: 'edit', draft: current.draft })) return;
    if (id) return read(id);
    setCurrent(undefined);
    setEdited(undefined);
    setError('');
    setFailedRead(undefined);
    setLocation();
  }

  function resolveConflict(keepEdits: boolean) {
    if (!conflict || !current || !local) return;
    receive(conflict);
    if (keepEdits && !conflict.pending) {
      const changed = changedFields(current.draft, local);
      setEdited({ ...conflict.draft, ...Object.fromEntries(changed.map(key => [key, local[key]])) });
      pauseSync(true);
    }
    setConflict(undefined);
  }
  function recheckQueue() {
    setError('');
    setFailedRead(undefined);
    setRecheck(true);
  }
  const visibleBusy: Active | undefined = busy ?? (remote && !queueReadFailed ? {
    action:'message', messageId:remote.id, input:remote.command.input,
  } : undefined);
  return {
    index, session, preference, modelId, selectModel, loadingDefault, openSession,
    error: error || (failed ? builderError(new ApiError(failed,409,failed)) : ''), errorSource,
    dismissError: () => { if (!unknown && !conflict) setError(''); },
    busy: visibleBusy, locked, canLeave, writing: !!busy?.admitting || writing || !!retryWrite || queueReadFailed, running, retryWrite: !!retryWrite,
    conflict, resolveConflict, unknown, setEdited, modified: !!local, syncPaused,
    refresh: retry ?? (unknown ? () => read(unknown.id, unknown)
      : queueReadFailed ? recheckQueue : failedRead ? () => openSession(failedRead) : undefined),
    stopChecking: unknown && unresolved ? () => {
      setUnknown(undefined);
      setError('已停止核对。原请求可能仍在处理，请在提交前核对会话内容。');
    } : undefined,
    input, setInput, files,
    outbox: outbox.filter(item => item.id !== visibleBusy?.messageId && item.id !== unknown?.messageId
      && item.sessionId === (sessionId ?? failedStart)),
    paused: !!paused || !!failed, retryHead: !!failed || (!!head && paused?.messageId === head.id),
    resume: () => failed && head ? persist(head.sessionId,clientUuid(),{action:'retry',previous:head.id}) : pauseQueue(undefined), removeMessage,
    guard: writing || !!retryWrite || (!!head && !head.stored) || !!local || (!!busy && !(durable && busy.messageId))
      || !!unknown || !!files.files.length || Object.values(inputs).some(value => value.trim()),
    start,
    onMode: (mode: Mode) => current ? submit({ action: 'mode', mode }) : selectMode(mode),
    message,
    save: () => submit({action: 'save'}),
    sync: () => local && submit({ action: 'edit', draft: local }),
    act: (action: 'approve'|'reject'|'undo') => submit({ action }),
  };
}
export type Builder = ReturnType<typeof useBuilder>;
