import { useEffect, useRef, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { agentEventSchema, type AgentEvent } from '../../../../../packages/contracts/agent';
import type { AgentRunView } from '../../../../../packages/contracts/agent/executions';
import type { MobilePresentation, MobileRunResponse, MobileSessionSummary } from '../../../../../packages/contracts/agent/mobile-home';
import { api, ApiError, errorText } from '../../api';
import { clientUuid } from '../../uuid';
import { studioHref } from '../../routes';
import { agentRunMessages, isAgentRunActive, mergeAgentEvents } from '../agents/useAgentDebug';

export function useMobileExperience(homeId: string, initialSession?: string) {
  const client = useQueryClient();
  const [sessionId, setSessionId] = useState(initialSession ?? ''), [selectedRun, setSelectedRun] = useState('');
  const [error, setError] = useState(''), [submitting, setSubmitting] = useState(false), [unknown, setUnknown] = useState(false), [reconnecting, setReconnecting] = useState(false);
  const pending = useRef<{ key: string; input: string; sessionId?: string; applicationId?:string } | null>(null), posting = useRef(false);
  const published = useQuery({ queryKey: ['mobile-home-published', homeId], queryFn: () => api<MobilePresentation>(`/studio/mobile-homes/${homeId}/published`), enabled: Boolean(homeId && !sessionId), retry: false });
  const session = useQuery({ queryKey: ['mobile-home-session', homeId, sessionId], queryFn: () => api<{ presentation: MobilePresentation; runs: AgentRunView[] }>(`/studio/mobile-homes/${homeId}/sessions/${sessionId}`), enabled: Boolean(homeId && sessionId), retry: false, refetchInterval: query => query.state.data?.runs.some(run => isAgentRunActive(run.status)) ? 2000 : false });
  const history = useQuery({ queryKey: ['mobile-home-sessions', homeId], queryFn: () => api<{ items: MobileSessionSummary[] }>(`/studio/mobile-homes/${homeId}/sessions`), enabled: Boolean(homeId), retry: false });
  const runs = session.data?.runs ?? [], run = runs.find(item => item.id === selectedRun) ?? runs[0];
  const busy = runs.some(item => isAgentRunActive(item.status) || item.status === 'unknown');
  const eventsQuery = useQuery({ queryKey: ['agent-events', run?.id], queryFn: async () => {
    let cursor = '0', result: AgentEvent[] = [];
    for (let page = 0; page < 100; page++) { const response = await api<{ items: AgentEvent[]; nextCursor: string | null }>(`/agent-runs/${run!.id}/events?after=${cursor}`); result = mergeAgentEvents(result, response.items, run!.id); if (!response.items.length || !response.nextCursor || response.nextCursor === cursor) return result; cursor = response.nextCursor; }
    throw new Error('运行事件超过本次读取上限，请进入观测记录查看。');
  }, enabled: Boolean(run?.id), retry: false, refetchInterval: run && isAgentRunActive(run.status) ? 2000 : false });
  const refresh = () => { if (sessionId) void session.refetch(); else void published.refetch(); void history.refetch(); if (run) void eventsQuery.refetch(); };
  useEffect(() => {
    if (!run || !isAgentRunActive(run.status) || typeof EventSource === 'undefined') return;
    const runId = run.id, known = client.getQueryData<AgentEvent[]>(['agent-events', runId]) ?? [];
    const source = new EventSource(`/api/agent-runs/${runId}/stream?after=${known.at(-1)?.eventSequence ?? '0'}`);
    source.addEventListener('agent.event', (event: MessageEvent<string>) => {
      try { const value = agentEventSchema.safeParse(JSON.parse(event.data)); if (!value.success || value.data.runId !== runId) return;
        client.setQueryData<AgentEvent[]>(['agent-events', runId], current => mergeAgentEvents(current ?? [], [value.data], runId));
        if(value.data.eventType.startsWith('run.'))void client.invalidateQueries({ queryKey: ['mobile-home-session', homeId, sessionId] }); setReconnecting(false);
      } catch { void client.invalidateQueries({ queryKey: ['mobile-home-session', homeId, sessionId] }); }
    });
    source.onopen = () => setReconnecting(false); source.onerror = () => setReconnecting(true);
    return () => source.close(); // 仅关闭观察连接，不停止后台执行。
  }, [run?.id, run?.status, homeId, sessionId, client]);
  const post = async () => {
    if (!pending.current || posting.current) return false;
    posting.current = true; setSubmitting(true); setError('');
    const request = pending.current;
    try {
      const response = await api<MobileRunResponse>(`/studio/mobile-homes/${homeId}/runs`, { method: 'POST', headers: { 'Idempotency-Key': request.key }, body: JSON.stringify({ input: request.input, ...(request.sessionId ? { sessionId: request.sessionId } : {}), ...(request.applicationId?{applicationId:request.applicationId}:{}) }) });
      client.setQueryData<{ presentation: MobilePresentation; runs: AgentRunView[] }>(['mobile-home-session', homeId, response.run.sessionId], previous => ({ presentation: response.presentation, runs: [response.run, ...(previous?.runs ?? []).filter(item => item.id !== response.run.id)] }));
      setSessionId(response.run.sessionId); setSelectedRun(response.run.id); pending.current = null; setUnknown(false);
      const params = new URLSearchParams(window.location.hash.split('?')[1] ?? ''); params.set('home', homeId); params.set('session', response.run.sessionId); window.history.replaceState(null, '', studioHref('P17',params));
      void client.invalidateQueries({ queryKey: ['mobile-home-sessions', homeId] }); return true;
    } catch (cause) {
      const resultUnknown = !(cause instanceof ApiError) || cause.status >= 500;
      setUnknown(resultUnknown); setError(`${errorText(cause)}${resultUnknown ? ' 提交结果尚未确认，只能核对原提交，不能重新生成。' : ''}`);
      if (!resultUnknown) pending.current = null; return false;
    } finally { posting.current = false; setSubmitting(false); }
  };
  const send = async (input: string, applicationId?:string) => { if (!homeId || !input.trim() || busy || posting.current || pending.current) return false; pending.current = { key: clientUuid(), input: input.trim(), ...(applicationId&&!sessionId?{applicationId}:{}), ...(sessionId ? { sessionId } : {}) }; return post(); };
  const selectSession = (id: string) => { if (posting.current || unknown) return; setSessionId(id); setSelectedRun(''); setError(''); const params = new URLSearchParams(window.location.hash.split('?')[1] ?? ''); params.set('home', homeId); if (id) params.set('session', id); else params.delete('session'); window.history.replaceState(null, '', studioHref('P17',params)); };
  const cancel = async () => { if (!run || !isAgentRunActive(run.status)) return; try { await api(`/agent-runs/${run.id}/cancel`, { method: 'POST', body: '{}' }); refresh(); } catch (cause) { setError(errorText(cause)); } };
  return { presentation: sessionId ? session.data?.presentation : published.data, sessionId, run, runs, history: history.data?.items ?? [], events: eventsQuery.data ?? [], messages: agentRunMessages(runs, run?.id, eventsQuery.data ?? []), loading: sessionId ? session.isPending : published.isPending, loadError: sessionId ? session.error : published.error, eventsError: eventsQuery.error, error, submitting, unknown, busy, reconnecting, send, reconcile: post, refresh, selectSession, selectRun: setSelectedRun, cancel };
}
