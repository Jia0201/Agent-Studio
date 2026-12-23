import { useEffect, useRef, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { api, ApiError, type Actor } from '@/shared/api/client';
import { clientUuid } from '@/shared/lib/uuid';
import { useSessionFiles } from '@/shared/ui/SessionFiles';
import { controlledSessionMode } from '@agent-studio/contracts/legacy/agent/sandbox';
import { commitStudioLocation, currentPathname, currentSearchParams, HOME_HREF } from '@/router';
import { creationExecution, initialExecution, newApplicationExecution } from '@/features/agents/creation/execution';
import {
  builderError, builderExecutionError, changedFields, draftChanged, emptyDraft, needsVerification, sessionPath, sessionsPath, submitCommand,
  type BuilderRecord, type Command, type Draft, type Mode, type Session, type SessionIndex,
} from './session';

type Request = { action: Command['action']; id: string; key: string; submitted?: Draft };
type Active = { action: Command['action']|'read'; input?: string; reply?: string; records?: BuilderRecord[]; starting?: Session; background?: boolean };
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
  const index = useQuery({
    queryKey: ['agent-builder', 'sessions', actor?.userId, actor?.workspaceId],
    queryFn: ({signal}) => api<SessionIndex>(sessionsPath, {signal}),
    enabled: active, retry: false, staleTime: 0,
  });
  const [selectedMode, selectMode] = useState<Mode>();
  const [current, setCurrent] = useState(initialSession);
  const files = useSessionFiles(active && controlledSessionMode(index.data?.sandboxMode)
    ? JSON.stringify([actor?.workspaceId, actor?.userId, current?.id]) : null, true);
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
  const [busy, setBusy] = useState<Active>();
  const [error, setError] = useState('');
  const [unknown, setUnknown] = useState<Request>();
  const [unresolved, setUnresolved] = useState(false);
  const [conflict, setConflict] = useState<Session>();
  const [failedRead, setFailedRead] = useState<string>();
  const inflight = useRef<AbortController | null>(null);
  const preference = selectedMode ?? index.data?.preference ?? 'smart';
  const choices = index.data?.models ?? [];
  const selection = index.data?.defaultDeploymentId ?? (choices.length === 1 ? choices[0].id : '');
  const modelId = choices.some(m => m.id === selection) ? selection : '';
  const loadingDefault = index.isFetching && !current;
  const local = changes(current, edited);
  const session = busy?.starting ?? (current && local ? { ...current, draft: local } : current);
  const locked = queued || (!!busy && !busy.background) || !!unknown || !!conflict;
  const setInput = (value: string, id = current?.id ?? '') => setInputs(values => ({ ...values, [id]: value }));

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
    const newerEdit = request?.action === 'edit' && latest.current !== request.submitted;
    if (newerEdit) pauseSync(false);
    else if (request?.action !== 'mode') setEdited(undefined);
    if (request?.action === 'start' || request?.action === 'message') {
      files.clear();
      setInput('', request.action === 'start' ? '' : request.id);
    }
    if (request?.action === 'start' || request?.action === 'mode') selectMode(result.mode);
    if (result.id !== current?.id) setLocation(result.id);
    if (request?.action === 'save' || (!request && result.application)) {
      for (const key of ['agent-applications', 'studio-overview', 'agent-application']) {
        void client.invalidateQueries({ queryKey: [key] });
      }
    }
    void index.refetch();
  }

  async function submit(command: Command, background = false) {
    if (locked || waiting.current || (inflight.current && !editing.current)) return;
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
      if (!base || !value || (!value.deploymentId && (index.data?.sandboxMode !== 'execution' || (!!base.application && !value.execution?.modelRoles)))
        || !value.name.trim() || !draftChanged({...base, draft: value})
        || builderExecutionError(value, index.data?.sandboxMode, index.data?.models)) return;
      if (!base.application && (!value.execution || (index.data?.sandboxMode === 'execution' && !value.execution.modelRoles)))
        command = {...command, draft: {...value, execution:newApplicationExecution(value.execution ?? initialExecution(), index.data?.sandboxMode)}};
    }
    if ('draft' in command && command.draft?.execution) {
      if (builderExecutionError(command.draft, index.data?.sandboxMode, index.data?.models)) return;
      const execution = creationExecution(command.draft.execution, {allowSupervisorMembers:true});
      command = { ...command, draft: {...command.draft, execution} };
    }
    const id = base?.id ?? clientUuid();
    const key = clientUuid();
    const request: Request = { action:command.action, id, key, submitted: draft };
    const signal = begin({
      background, action: command.action, input: 'input' in command ? command.input : undefined,
      starting: command.action === 'start' ? {
        id, revision: 0, mode: command.mode, builderDeploymentId: command.builderDeploymentId,
        turns: [], draft: emptyDraft(),
      } : undefined,
    });
    try {
      const result = await submitCommand(id, base?.revision ?? 0, key, command, signal, reply => {
        if (!signal.aborted && inflight.current?.signal === signal)
          setBusy(activity => activity && {...activity, reply});
      }, record => {
        if (!signal.aborted && inflight.current?.signal === signal)
          setBusy(activity => activity && {...activity, records:[...(activity.records ?? []), record]});
      });
      if (signal.aborted) return;
      if (result.id !== id || result.revision !== (base?.revision ?? 0) + 1
          || (result.lastRequestKey && result.lastRequestKey !== key)) throw new Error('返回的会话与本次提交不一致');
      receive(result, request);
      return result;
    } catch (cause) {
      if (signal.aborted) return;
      if (draft || command.action === 'edit') pauseSync(true);
      if (needsVerification(cause)) setUnknown(request);
      if (cause instanceof ApiError && [cause.code, cause.message].includes('BUILDER_RESOURCE_UNAVAILABLE')) {
        void client.invalidateQueries({ queryKey: ['agent-resources'] });
      }
      if (cause instanceof ApiError && [cause.code, cause.message].includes('BUILDER_MODEL_UNAVAILABLE')) {
        void client.invalidateQueries({ queryKey: ['deployments'] });
        void index.refetch();
      }
      setError(builderError(cause));
    } finally {
      finish(signal);
    }
  }

  useEffect(() => {
    if (!active || !local || current?.pending || busy || locked || syncPaused ||
      builderExecutionError(local, index.data?.sandboxMode, index.data?.models) || local.systemPrompt.length > 32000) return;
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
      if (result.id !== id) throw new Error('返回的会话与请求不一致');
      if (check && result.lastRequestKey !== check.key) {
        if (result.revision === current?.revision) {
          setUnresolved(true);
          setError('会话中尚未查到本次操作的结果，可能仍在处理。');
          return;
        }
        if (local && result.revision !== current?.revision) {
          setConflict(result);
        } else {
          receive(result);
          setError('未能确认刚才的操作。已读取最新会话，请核对内容后再决定是否提交。');
        }
      } else receive(result, check);
      setUnknown(undefined);
    } catch (cause) {
      if (signal.aborted) return;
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
  useEffect(() => {
    if (routeId && routeId !== current?.id) {
      if (/^[a-zA-Z0-9_-]{1,64}$/.test(routeId)) void read(routeId);
      else setError('会话编号无效，请检查会话链接。');
    }
    if (!routeId && current && !initialSession && currentPathname() === HOME_HREF) {
      setCurrent(undefined);
      setEdited(undefined);
      setBusy(undefined);
      setError('');
      setUnknown(undefined);
      setConflict(undefined);
      setFailedRead(undefined);
    }
    return () => {
      inflight.current?.abort();
      inflight.current = null;
      editing.current = null;
    };
  }, [routeId]);

  async function openSession(id: string) {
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
  return {
    index, session, preference, modelId, loadingDefault, openSession, error, busy, locked,
    conflict, resolveConflict, unknown, setEdited, modified: !!local, syncPaused,
    refresh: unknown ? () => read(unknown.id, unknown) : failedRead ? () => openSession(failedRead) : undefined,
    stopChecking: unknown && unresolved ? () => {
      setUnknown(undefined);
      setError('已停止核对。原请求可能仍在处理，请在提交前核对会话内容。');
    } : undefined,
    input: inputs[current?.id ?? ''] ?? '', setInput, files,
    guard: !!local || !!busy || !!unknown || !!files.files.length || Object.values(inputs).some(value => value.trim()),
    start: (input: string) => submit({ action: 'start', input, mode: preference, builderDeploymentId: modelId, ...files.payload }),
    onMode: (mode: Mode) => current ? submit({ action: 'mode', mode }) : selectMode(mode),
    message: (input: string) => submit({ action: 'message', input, ...files.payload }),
    save: () => submit({action: 'save'}),
    sync: () => local && submit({ action: 'edit', draft: local }),
    act: (action: 'approve'|'reject'|'undo') => submit({ action }),
  };
}
export type Builder = ReturnType<typeof useBuilder>;
