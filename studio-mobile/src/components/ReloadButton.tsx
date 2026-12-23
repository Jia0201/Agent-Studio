import { useRef, useState } from 'react';
import './reload.css';

type Props = { onReload: () => Promise<void> | void; busy?: boolean };

export function ReloadButton({ onReload, busy = false }: Props) {
  const inFlight = useRef(false);
  const [pending, setPending] = useState(false);
  const loading = busy || pending;
  async function reload() {
    if (busy || inFlight.current) return;
    inFlight.current = true;
    setPending(true);
    try {
      await onReload();
    } finally {
      inFlight.current = false;
      setPending(false);
    }
  }
  return (
    <button type="button" className="mobile-reload" onClick={reload} disabled={loading} aria-busy={loading}>
      <svg aria-hidden="true" width="16" height="16" viewBox="0 0 24 24" fill="none"
        stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round">
        <path d="M20 11a8 8 0 0 0-14-4l-2 3m0-6v6h6M4 13a8 8 0 0 0 14 4l2-3m0 6v-6h-6" />
      </svg>
      重新加载
    </button>
  );
}
