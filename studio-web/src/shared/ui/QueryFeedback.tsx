import { useRef, useState, type ReactNode } from 'react';
import { Cloud, Ellipsis, RefreshCw } from 'lucide-react';
import { errorText } from '@/shared/api/client';
import { displayError } from '@/shared/api/errorMessage';
import { Button } from './primitives';
import './query-feedback.css';

type RefreshProps = {
  onRefresh: () => void | Promise<unknown>;
  busy?: boolean;
  label?: string;
  iconOnly?: boolean;
  'aria-label'?: string;
};

export function RefreshButton({
  onRefresh, busy = false, label = '刷新', iconOnly = false, 'aria-label': name,
}: RefreshProps) {
  const active = useRef(false);
  const [pending, setPending] = useState(false);
  const refreshing = busy || pending;

  async function refresh() {
    if (active.current || busy) return;
    active.current = true;
    setPending(true);
    try {
      await onRefresh();
    } finally {
      active.current = false;
      setPending(false);
    }
  }

  return (
    <Button className="studio-refresh" size={iconOnly ? 'icon' : 'default'}
      aria-label={name ?? label} title={iconOnly ? name ?? label : undefined}
      aria-busy={refreshing} disabled={refreshing} onClick={refresh}>
      <RefreshCw aria-hidden="true" />
      {!iconOnly && label}
    </Button>
  );
}

// Only retry reads. A failed submission may already have reached its destination.
export function StudioQueryError({ error, retry, busy, children, label = '重新加载' }: {
  error: unknown;
  retry: RefreshProps['onRefresh'];
  busy?: boolean;
  children?: ReactNode;
  label?: string;
}) {
  return (
    <div className="studio-query-error">
      <span className="studio-query-symbol" aria-hidden="true"><Cloud /><Ellipsis /></span>
      <p role="alert">{typeof error === 'string' ? displayError(error) : errorText(error)}</p>
      <div className="studio-query-actions">
        <RefreshButton label={label} busy={busy} onRefresh={retry} />
        {children}
      </div>
    </div>
  );
}
