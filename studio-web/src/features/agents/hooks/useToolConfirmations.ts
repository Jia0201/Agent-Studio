import { useEffect, useRef, useState } from 'react';
import { useQueryClient } from '@tanstack/react-query';
import type { AgentRunView, ToolConfirmationView, ToolDecisionReceipt } from '@agent-studio/contracts/legacy/agent/executions';
import { api, ApiError } from '@/shared/api/client';

type Decision = 'approve' | 'reject';
type Outcome = 'sending' | 'accepted' | 'unknown' | 'conflict' | 'denied';
export type ToolReview = {
  sessionId: string;
  runId: string;
  items: { ticket: ToolConfirmationView; expired: boolean; outcome?: Outcome }[];
  refresh: () => void;
  decide: (ticket: ToolConfirmationView, decision: Decision) => void;
};

const approvalId = /^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/i;
export function pendingToolTickets(run?: AgentRunView): ToolConfirmationView[] {
  if (run?.status !== 'waiting_tool_confirmation' || !Array.isArray(run.toolConfirmations)) return [];
  const tickets = run.toolConfirmations;
  return tickets.filter(ticket => ticket && typeof ticket.id === 'string' && approvalId.test(ticket.id)
    && tickets.filter(item => item?.id === ticket.id).length === 1
    && typeof ticket.toolName === 'string' && ticket.toolName.trim()
    && typeof ticket.canDecide === 'boolean'
    && (ticket.targetMemberName === undefined || typeof ticket.targetMemberName === 'string')
    && typeof ticket.expiresAt === 'string' && ticket.expiresAt.endsWith('Z') && Number.isFinite(Date.parse(ticket.expiresAt))
    && (ticket.inputSha256 === undefined || (typeof ticket.inputSha256 === 'string' && /^[a-f0-9]{64}$/i.test(ticket.inputSha256))));
}

// Keep only a tab-local replay guard, never a tool name, decision, arguments or credentials.
const storageKey = 'studio.toolConfirmation.guards';
function replayGuard(ticket: ToolConfirmationView, mark?: boolean) {
  try {
    const entries: Record<string, number> = JSON.parse(sessionStorage.getItem(storageKey) ?? '{}');
    for (const [id, until] of Object.entries(entries)) {
      if (!approvalId.test(id) || !Number.isFinite(until) || until <= Date.now()) delete entries[id];
    }
    if (mark === undefined) return Object.hasOwn(entries, ticket.id);
    if (mark) entries[ticket.id] = Date.parse(ticket.expiresAt);
    else delete entries[ticket.id];
    sessionStorage.setItem(storageKey, JSON.stringify(entries));
  } catch {
    // Private browsing may disable sessionStorage. The in-memory lock still protects this page.
  }
  return false;
}

export function useToolConfirmations(run?: AgentRunView): ToolReview | undefined {
  const client = useQueryClient();
  const decisions = useRef(new Map<string, Outcome>());
  const [tick, update] = useState(0);
  const tickets = pendingToolTickets(run);
  const now = Date.now();
  const next = Math.min(...tickets.map(item => Date.parse(item.expiresAt)).filter(until => until > now));
  useEffect(() => {
    if (!Number.isFinite(next)) return;
    const timer = setTimeout(() => update(i => i + 1), Math.min(2147483647, Math.max(0, next - Date.now())));
    return () => clearTimeout(timer);
  }, [next, tick]);

  if (run?.status !== 'waiting_tool_confirmation') return;
  const { id: runId, sessionId } = run;
  const key = (ticket: ToolConfirmationView) => JSON.stringify([sessionId, runId, ticket.id]);
  function record(ticket: ToolConfirmationView, outcome: Outcome) {
    decisions.current.set(key(ticket), outcome);
    update(i => i + 1);
  }
  async function refresh() {
    // A definitive pre-admission refusal may become actionable after a permission change.
    const denied = tickets.filter(ticket => decisions.current.get(key(ticket)) === 'denied');
    await client.refetchQueries({queryKey:['agent-events', runId], type:'active'});
    if (denied.length && !client.getQueryState(['agent-events', runId])?.error) {
      for (const ticket of denied) decisions.current.delete(key(ticket));
      update(i => i + 1);
    }
  }
  async function decide(ticket: ToolConfirmationView, decision: Decision) {
    const current = client.getQueryData<AgentRunView>(['agent-run', runId]);
    const live = pendingToolTickets(current).find(item => item.id === ticket.id);
    if (current?.id !== runId || current.sessionId !== sessionId || !live?.canDecide
      || live.toolName !== ticket.toolName || live.targetMemberName !== ticket.targetMemberName || live.inputSha256 !== ticket.inputSha256
      || live.expiresAt !== ticket.expiresAt || Date.parse(live.expiresAt) <= Date.now()
      || decisions.current.has(key(ticket)) || replayGuard(ticket)) return;
    record(ticket, 'sending');
    replayGuard(ticket, true);
    try {
      const receipt = await api<ToolDecisionReceipt>(
        `/agent-runs/${encodeURIComponent(runId)}/tool-confirmations/${ticket.id}?sessionId=${encodeURIComponent(sessionId)}`,
        {method:'POST', body:JSON.stringify({decision}), signal:AbortSignal.timeout(20000)},
      );
      record(ticket, receipt?.accepted === true && receipt.confirmationId === ticket.id ? 'accepted' : 'unknown');
    } catch (error) {
      if (error instanceof ApiError && [400,401,403,404].includes(error.status)) {
        replayGuard(ticket, false);
        record(ticket, 'denied');
      } else if (error instanceof ApiError && error.status === 409 && !/UNKNOWN|PENDING|IN_PROGRESS/.test(error.code ?? '')) {
        record(ticket, 'conflict');
      } else record(ticket, 'unknown');
    } finally {
      // Only the original run's events can confirm resumption, cancellation or completion.
      void client.invalidateQueries({ queryKey:['agent-events', runId] });
    }
  }
  return {
    runId, sessionId, decide, refresh,
    items: tickets.map(ticket => ({
      ticket, expired: Date.parse(ticket.expiresAt) <= now,
      outcome: decisions.current.get(key(ticket)) ?? (replayGuard(ticket) ? 'unknown' : undefined),
    })),
  };
}
