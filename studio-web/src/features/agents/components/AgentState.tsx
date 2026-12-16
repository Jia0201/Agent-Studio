import { AlertTriangle, FileQuestion, LoaderCircle, RefreshCw } from 'lucide-react';
import type { DataState, FeatureAction, RunStatus } from '@/features/agents/types';
import { runStatusPresentation } from '@/features/agents/lib/stateMatrix';

export function AgentStatusBadge({ status }: { status: RunStatus }) {
  const value = runStatusPresentation[status];
  return <span className={`as-status as-status--${value.tone}`} data-terminal={value.terminal}>{value.label}</span>;
}

export function AgentDataState({ state, title, description, action }: { state: Exclude<DataState, 'ready' | 'idle'>; title: string; description?: string; action?: FeatureAction }) {
  const Icon = state === 'loading' ? LoaderCircle : state === 'error' || state === 'conflict' ? AlertTriangle : FileQuestion;
  return <section className={`as-data-state as-data-state--${state}`} role={state === 'error' || state === 'conflict' ? 'alert' : 'status'} aria-live="polite">
    <Icon className={state === 'loading' ? 'as-spin' : undefined} aria-hidden="true" />
    <div><h2>{title}</h2>{description && <p>{description}</p>}</div>
    {action && <button type="button" className="as-button as-button--secondary" onClick={action.onClick} disabled={action.disabled}>{action.icon ?? <RefreshCw aria-hidden="true" />}{action.label}</button>}
  </section>;
}

export function AgentSkeleton({ rows = 4 }: { rows?: number }) {
  return <div className="as-skeleton" role="status" aria-label="正在加载">{Array.from({ length: rows }, (_, index) => <span key={index} />)}</div>;
}

