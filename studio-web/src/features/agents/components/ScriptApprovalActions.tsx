import { useEffect, useRef, useState } from 'react';
import { api } from '@/shared/api/client';
import type { ToolReview } from '../hooks/useToolConfirmations';
import '../styles/script-mode.css';

type Ticket = ToolReview['items'][number]['ticket'];
type ScriptPreview = {code: string; approvalId: string; runId: string; inputSha256: string};
type State = {phase: 'closed' | 'loading' | 'failed'} | {phase: 'ready'; code: string};

async function verifiedPreview(review: ToolReview, ticket: Ticket, signal: AbortSignal) {
  const {sessionId, runId} = review;
  const query = new URLSearchParams({sessionId,runId});
  const source = await api<ScriptPreview>(
    '/agent-python/approvals/' + encodeURIComponent(ticket.id) + '?' + query,
    {signal, cache:'no-store', redirect:'error', referrerPolicy:'no-referrer'},
  );
  if (source?.approvalId !== ticket.id || source.runId !== runId ||
      source.inputSha256 !== ticket.inputSha256 || typeof source.code !== 'string' ||
      !source.code.trim() || source.code.length > 16384 || source.code.includes('\0')) return;
  const bytes = new TextEncoder().encode(source.code);
  if (bytes.length > 16384) return;
  const digest = await crypto.subtle.digest('SHA-256', ticket.toolName === 'studio_python' ? bytes :
    new TextEncoder().encode(ticket.toolName + '\0' + source.code));
  const hex = Array.from(new Uint8Array(digest), byte => byte.toString(16).padStart(2, '0')).join('');
  if (hex === source.inputSha256.toLowerCase() && Date.parse(ticket.expiresAt) > Date.now())
    return source.code;
}

// Mounted only for the current actionable ticket. Never put source in the run or query caches.
export function ScriptApprovalActions({review, ticket, authorized}: {
  review: ToolReview; ticket: Ticket; authorized: boolean;
}) {
  const [state, setState] = useState<State>({phase:'closed'});
  const request = useRef<AbortController | null>(null);
  const available = authorized && !!ticket.inputSha256;
  const approve = available && (state.phase === 'closed' || state.phase === 'ready');

  useEffect(() => {
    const hide = () => {
      request.current?.abort();
      setState(previous => previous.phase === 'loading' ? {phase:'failed'} :
        previous.phase === 'ready' ? {phase:'closed'} : previous);
    };
    window.addEventListener('pagehide', hide);
    return () => {
      request.current?.abort();
      window.removeEventListener('pagehide', hide);
    };
  }, []);

  async function preview() {
    if (!available || state.phase === 'loading' || Date.parse(ticket.expiresAt) <= Date.now()) return;
    if (state.phase === 'ready') {
      setState({phase:'closed'});
      return;
    }
    const controller = new AbortController();
    request.current = controller;
    setState({phase:'loading'});
    const code = await verifiedPreview(review, ticket, controller.signal).catch(() => undefined);
    if (!controller.signal.aborted) setState(code ? {phase:'ready',code} : {phase:'failed'});
  }

  function decide(decision: 'approve' | 'reject') {
    if (decision === 'approve' && !approve) return;
    request.current?.abort();
    setState({phase:'closed'});
    review.decide(ticket, decision);
  }

  return <>
    {state.phase === 'ready' && <pre className="as-script-source" aria-label="待审批脚本" tabIndex={0}
      dir="ltr" translate="no">{state.code}</pre>}
    {(!available || state.phase === 'failed') && <p role="alert">暂时无法核验脚本，不能同意本次调用。</p>}
    <div className="as-inline-actions as-script-actions">
      {available && <button className="as-button" type="button" aria-expanded={state.phase === 'ready'}
        disabled={state.phase === 'loading'} onClick={preview}>
        {state.phase === 'ready' ? '收起脚本' : state.phase === 'loading' ? '正在核验…' :
          state.phase === 'failed' ? '重新查看脚本' : '查看脚本'}
      </button>}
      <button className="as-button" type="button" onClick={() => decide('reject')}>拒绝</button>
      <button className="as-button as-button--primary" disabled={!approve} type="button"
        onClick={() => decide('approve')}>同意本次调用</button>
    </div>
  </>;
}
