import { LoaderCircle } from 'lucide-react';

export function PreviewCardsLoading({ grid, label, compact }: {
  grid: 'ex-skeleton-grid' | 'mh-library-grid' | 'a2ui-guide-grid';
  label: string;
  compact?: boolean;
}) {
  return (
    <div className={grid} data-compact={compact || undefined} role="status" aria-label={label}>
      {[0, 1, 2, 3].map(index => (
        <div className="ex-loading-card" aria-hidden="true" key={index} />
      ))}
    </div>
  );
}

export function EditorLoading({ label }: { label: string }) {
  return (
    <div className="ex-loading-label" role="status">
      <LoaderCircle aria-hidden="true" />
      {label}
    </div>
  );
}

// Match the workspace columns without requesting H5 access before the draft is ready.
export function PreviewLoading({ historyOpen }: { historyOpen: boolean }) {
  return (
    <div className="ex-detail ex-loading-workspace">
      <div className="ex-toolbar ex-detail-toolbar" aria-hidden="true">
        <div className="ex-loading-line" />
      </div>
      <div className={`ex-workspace${historyOpen ? '' : ' ex-history-collapsed'}`}>
        <div className="ex-history" hidden={!historyOpen} aria-hidden="true">
          <div className="ex-history-head"><div className="ex-loading-line" /></div>
        </div>
        <div className="ex-phone-column">
          <div className="ex-phone-stage-bar" />
          <div className="ex-phone-stage">
            <div className="ex-loading-device">
              <EditorLoading label="正在读取体验配置…" />
            </div>
          </div>
        </div>
        <div className="ex-information" aria-hidden="true">
          <div className="ex-information-scroll">
            <div className="ex-loading-line" />
            <div className="ex-binding-grid">
              <div className="ex-loading-slot" />
              <div className="ex-loading-slot" />
            </div>
          </div>
        </div>
      </div>
    </div>
  );
}
