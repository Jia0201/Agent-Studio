import { useEffect, useState } from 'react';
import { api, type Actor } from '@/shared/api/client';

export type ScriptMode = 'auto' | 'confirm' | 'full';

export type ScriptModeControl = {
  mode: ScriptMode;
  setMode: (value: ScriptMode) => void;
  reset: () => void;
  bindFirstSession: (sessionId: string) => void;
};

type Scope = {
  actor?: Actor;
  applicationId: string | null;
  revision: number;
  sessionId?: string | null;
  startsNewSession?: boolean;
  personalDebug: boolean;
  checkingSession?: boolean;
};

/** Never store a permission choice across actors, drafts or chat sessions. */
export function useAgentPython({actor, applicationId, revision, sessionId, startsNewSession = false, personalDebug, checkingSession}: Scope):
  ScriptModeControl | undefined {
  const eligibility = personalDebug && applicationId && actor?.workspaceId && actor.userId && revision > 0
    ? JSON.stringify([actor.workspaceId, actor.userId, actor.role, applicationId, revision])
    : null;
  const [allowed, setAllowed] = useState<string>();
  const [selection, select] = useState<{scope: string; mode: ScriptMode}>();
  const accessScope = JSON.stringify([eligibility, sessionId]);
  const scope = JSON.stringify([eligibility, sessionId, startsNewSession]);

  useEffect(() => {
    setAllowed(undefined);
    if (!eligibility || !applicationId || checkingSession) return;
    const controller = new AbortController();
    const params = new URLSearchParams({applicationId});
    if (sessionId) params.set('sessionId', sessionId);
    void api<{enabled?: unknown}>('/agent-python?' + params, {
      signal: controller.signal, cache: 'no-store', redirect: 'error',
    }).then(result => {
      if (!controller.signal.aborted && result?.enabled === true) setAllowed(accessScope);
    }).catch(() => {
      // A missing or unreachable capability must not block ordinary conversations.
      if (!controller.signal.aborted) setAllowed(undefined);
    });
    return () => controller.abort();
  }, [eligibility, applicationId, sessionId, accessScope, checkingSession]);

  useEffect(() => {
    select(previous => previous?.scope === scope ? previous : undefined);
  }, [scope]);

  if (checkingSession || !eligibility || allowed !== accessScope) return;
  return {
    mode: selection?.scope === scope ? selection.mode : 'auto',
    setMode: mode => select({scope, mode}),
    reset: () => select(undefined),
    bindFirstSession: assignedId => {
      // A provisional first turn only becomes a session once the server acknowledges it.
      if ((!sessionId || startsNewSession) && assignedId) select(previous => previous?.scope === scope
        ? {...previous, scope: JSON.stringify([eligibility, assignedId, false])} : previous);
    },
  };
}
