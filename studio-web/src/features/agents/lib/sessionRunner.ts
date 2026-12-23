import { gatewaySessionMatches, type SessionIsolationMode } from '@agent-studio/contracts/legacy/agent/sandbox';

export type SessionRunner = 'managed' | 'gateway' | 'unconfirmed' | 'mismatch';
export type SessionIdentity = {
  runner?: string;
  officialSessionId: string;
  officialRuntimeSessionId: string;
};

// This only allows a capability check. Files and Python each require their own server grant.
export function canRequestSessionTools(
  mode: SessionIsolationMode | undefined, runner: SessionRunner | undefined,
): boolean {
  if (runner === 'managed') return mode === 'execution'; // Next message opens a new gateway session.
  return (mode === 'execution' || mode === 'required') && (!runner || runner === 'gateway');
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
