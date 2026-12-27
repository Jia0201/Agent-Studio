import { useEffect, useRef, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import type { H5Notice } from '@agent-studio/contracts/h5-control';
import { commitStudioLocation, currentSearchParams } from '@/router';
import { errorText } from '@/shared/api/client';
import { directoryScope } from '../api/directory';
import { previewSession } from '../api/experienceApi';
import type { H5FrameHandle } from '../H5Frame';

function sync(sessionId: string | null, runId?: string | null) {
  const next = currentSearchParams();
  if (sessionId) next.set('session', sessionId);
  else next.delete('session');
  if (runId) next.set('run', runId);
  else next.delete('run');
  commitStudioLocation('/experience?' + next, true);
}

const finished = new Set(['succeeded', 'failed', 'cancelled', 'timed_out', 'unknown']);

type Options = {
  id: string;
  desired: string;
  enabled: boolean;
  onCreated: (sessionId: string) => void;
  onError: (message: string) => void;
};

export function usePreviewSession({id, desired, enabled, onCreated, onError}: Options) {
  const [user, space] = directoryScope(useQueryClient());
  const frame = useRef<H5FrameHandle>(null);
  const [connected, setConnected] = useState(false);
  const [switching, setSwitching] = useState(false);
  const [sessionId, setSessionId] = useState('');
  const [live, setLive] = useState<{ id: string | null; status?: string }>();
  const connectedRevision = useRef<string | undefined>(undefined);
  const active = useRef('');
  const requested = useRef(desired);
  const generation = useRef(0);

  function reset() {
    active.current = '';
    setSessionId('');
    setLive(undefined);
  }

  useEffect(() => {
    requested.current = desired;
    reset();
    setConnected(false);
    setSwitching(false);
    return () => { generation.current++; };
  }, [id, user, space]);

  // H5 owns the live event feed. Read management-only IDs and timing once on completion.
  const complete = !!live?.id && !!live.status && finished.has(live.status);
  const session = useQuery({
    queryKey: ['experience-preview-session', user, space, id, sessionId, complete ? live.id : null],
    queryFn: ({ signal }) => previewSession(id, sessionId, signal),
    enabled: enabled && connected && !!sessionId && complete,
    refetchOnWindowFocus: false,
    refetchOnReconnect: false,
    retry: false,
    gcTime: 0,
  });

  function onConnected(ready: boolean, revision?: string) {
    connectedRevision.current = ready ? revision : undefined;
    setConnected(ready);
    if (!ready && active.current) {
      requested.current = active.current;
      reset();
    }
  }

  function onNotice(value: H5Notice) {
    if (value.type === 'agent-studio.h5.session-changed') {
      if (requested.current && value.sessionId !== requested.current) return;
      const restoring = !!requested.current;
      requested.current = '';
      if (active.current === (value.sessionId ?? '')) return;
      active.current = value.sessionId ?? '';
      setSessionId(active.current);
      setLive(undefined);
      sync(value.sessionId);
      if (value.sessionId && !restoring) onCreated(value.sessionId);
    }
    if (value.type === 'agent-studio.h5.run-changed' && active.current === value.sessionId && !requested.current) {
      if (live?.id !== value.runId) sync(value.sessionId, value.runId);
      setLive({ id: value.runId, status: value.status });
    }
  }

  async function switchTo(next: string, revision?: string) {
    const target = frame.current;
    if (!connected || !target || switching || (next && active.current === next)) return;
    const stamp = ++generation.current;
    requested.current = next;
    onError('');
    setSwitching(true);
    try {
      if (next) {
        await target.command('select-session', next);
      } else {
        await target.command('new-session');
        if (stamp !== generation.current) return;
        reset();
        sync(null);
        if (revision !== connectedRevision.current) target.reconnect();
      }
    } catch (cause) {
      if (stamp !== generation.current) return;
      requested.current = '';
      sync(active.current || null);
      onError(errorText(cause));
    } finally {
      if (stamp === generation.current) setSwitching(false);
    }
  }

  useEffect(() => {
    if (connected && desired && desired !== active.current) void switchTo(desired);
  }, [connected, desired]);

  const presentation = session.data?.presentation;
  return {
    frame, connected, onConnected, onNotice, switching, sessionId,
    beginNew: (revision: string) => switchTo('', revision),
    selectSession: switchTo,
    selectRun: (runId: string) => sync(sessionId, runId),
    runs: session.data?.runs ?? [],
    status: complete ? undefined : live?.status,
    binding: presentation ? {
      homeId: presentation.homeId,
      applicationId: presentation.applicationId || presentation.document.applicationId || '',
    } : undefined,
    loading: complete && session.isPending,
    error: session.error ? errorText(session.error) : undefined,
    retry: () => { if (complete && enabled && connected) void session.refetch(); },
  };
}
