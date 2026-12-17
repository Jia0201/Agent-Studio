import { gatewaySessionMatches, type SessionIsolationMode } from '@agent-studio/contracts/legacy/agent/sandbox';
import type { AgentDraftDefinition } from '../types';

export type SessionRunner = 'managed' | 'gateway' | 'unconfirmed' | 'mismatch';
export type SessionIdentity = {
  runner?: string;
  officialSessionId: string;
  officialRuntimeSessionId: string;
};

// This only allows a capability check. Files and Python each require their own server grant.
export function canRequestSessionTools(
  mode: SessionIsolationMode | undefined, runner: SessionRunner | undefined, personalDebug: boolean,
): boolean {
  if (runner === 'managed') return mode === 'execution' && personalDebug;
  return (mode === 'execution' || mode === 'required') && (!runner || runner === 'gateway');
}

// This only controls the new draft's UI. The platform selects the runner from the frozen version.
export function needsManagedService(draft: AgentDraftDefinition): boolean {
  if (draft.runtime && draft.runtime !== 'agentscope') return false;
  const {members, execution} = draft;
  const staleDelegation = (draft.kind === 'multi' || execution?.collaboration === 'supervisor')
    && !!members[0]?.allowTargets?.length;
  return members.length > 1 || staleDelegation || members.some(member =>
    !!member.memoryResourceIds?.length || (member.memoryWrite ?? 'off') !== 'off'
  ) || execution?.mode === 'plan' || execution?.collaboration === 'teams'
    || typeof execution?.timeoutSeconds === 'number' || typeof execution?.maxTokens === 'number';
}

export function sessionRunner(mode: SessionIsolationMode, session: SessionIdentity): SessionRunner {
  const {officialSessionId: id, officialRuntimeSessionId: runtimeId, runner} = session;
  if (typeof id !== 'string' || typeof runtimeId !== 'string' || !id.trim() || !runtimeId.trim()) return 'unconfirmed';
  if (runner === 'managed') {
    return mode === 'execution' && ![id, runtimeId].some(value => /^(exec_|sbx_)/.test(value))
      ? 'managed' : 'mismatch';
  }
  return id === runtimeId && gatewaySessionMatches(mode, id) ? 'gateway' : 'mismatch';
}

export async function readExecutionRunner(sessionId: string, signal: AbortSignal): Promise<SessionRunner> {
  if (!/^[A-Za-z0-9_-]{1,64}$/.test(sessionId)) return 'unconfirmed';
  const response = await fetch('/v2/sessions/' + sessionId, {
    credentials: 'same-origin', cache: 'no-store', redirect: 'error',
    signal: AbortSignal.any([signal, AbortSignal.timeout(15000)]),
  });
  if (!response.ok) return 'unconfirmed';
  const session: SessionIdentity & {id: string} = await response.json();
  return session?.id === sessionId ? sessionRunner('execution', session) : 'unconfirmed';
}
