import { useCallback, useEffect, useRef, useState } from 'react';
import { isActive, type RunView, type StudioEvent } from '@agent-studio/contracts/legacy/index';
import { api } from '@/shared/api/client';

/** SSE 只作为变更通知；读持久化快照恢复断线，避免重放 delta 导致内容重复。 */
export function useRuns() {
  const [runs, setRuns] = useState<RunView[]>([]);
  const [reconnecting, setReconnecting] = useState<string[]>([]);
  const sources = useRef(new Map<string, { source: EventSource; cursor: number; refresh: () => void; close: () => void }>());
  const upsert = useCallback((incoming: RunView[]) => setRuns(current => {
    const next = new Map(current.map(run => [run.id, run]));
    for (const run of incoming) next.set(run.id, run);
    return [...next.values()];
  }), []);
  const activeIds = runs.filter(run => isActive(run.status)).map(run => run.id).sort().join(',');
  useEffect(() => {
    const ids = new Set(activeIds.split(',').filter(Boolean));
    for (const [id, connection] of sources.current) if (!ids.has(id)) { connection.close(); sources.current.delete(id); }
    for (const id of ids) {
      if (sources.current.has(id)) continue;
      const source = new EventSource(`/api/runs/${id}/events`);
      let closed = false, fetching = false, pending = false;
      let timer: ReturnType<typeof setTimeout> | undefined;
      const refresh = () => {
        if (closed) return;
        if (fetching) { pending = true; return; }
        fetching = true;
        void api<RunView>(`/runs/${id}`).then(run => { if (!closed) { upsert([run]); if (!isActive(run.status)) setReconnecting(previous => previous.filter(value => value !== id)); } }).catch(() => { if (!closed) setReconnecting(prev => [...new Set([...prev, id])]); }).finally(() => { fetching = false; if (pending && !closed) { pending = false; timer = setTimeout(refresh, 60); } });
      };
      const connection = { source, cursor: 0, refresh, close: () => { closed = true; source.close(); clearTimeout(timer); } };
      sources.current.set(id, connection);
      source.onmessage = message => {
        try {
          const event = JSON.parse(message.data) as StudioEvent;
          if (event.id <= connection.cursor || event.runId !== id) return;
          connection.cursor = event.id;
          setReconnecting(prev => prev.filter(value => value !== id));
          refresh();
        } catch { refresh(); }
      };
      source.onopen = () => { setReconnecting(prev => prev.filter(value => value !== id)); refresh(); };
      source.onerror = () => { if (!closed) { setReconnecting(prev => [...new Set([...prev, id])]); refresh(); } };
    }
  }, [activeIds, upsert]);
  useEffect(() => { const current = sources.current; const timer = setInterval(() => { for (const connection of current.values()) connection.refresh(); }, 5000); return () => { clearInterval(timer); for (const connection of current.values()) connection.close(); current.clear(); }; }, []);
  return { runs, upsert, reconnecting };
}
