import { useEffect, useRef, useState, type ReactNode } from 'react';
import { useIsFetching, useQueryClient } from '@tanstack/react-query';
import { workbenchScope } from '@/shared/api/workbenchServices';
import { FlaskConical, RefreshCw } from 'lucide-react';
import { Button } from '@/shared/ui';
import type { ObservationTab, StudioLocation } from '@/router';
import { OfficialDebug } from './OfficialDebug';
import { TelemetryObservabilityPanel } from './observability/TelemetryObservabilityPanel';

type RecordOptions = {
  embedded: boolean;
  active: boolean;
  toolbarHost: HTMLElement | null;
  refreshSignal: number;
};

const paths: Record<ObservationTab, string> = {
  telemetry: '/observability',
  debug: '/observability/debug',
  models: '/observability/history',
  usage: '/observability/usage',
};

export function ObservationWorkspace({
  active,
  location,
  onHref,
  records,
}: {
  active: boolean;
  location: StudioLocation;
  onHref: (href: string) => void;
  records: (route: 'history' | 'usage', options: RecordOptions) => ReactNode;
}) {
  const tab: ObservationTab = location.observationTab ?? 'telemetry';
  const scope = workbenchScope(useQueryClient());
  const [debugBusy, setDebugBusy] = useState(false);
  const queryBusy = useIsFetching({
    predicate: (query) =>
      tab === 'models'
        ? ['conversations', 'experiments', 'usage'].includes(String(query.queryKey[0]))
        : tab === 'usage'
          ? query.queryKey[0] === 'usage'
          : tab === 'telemetry'
            ? ['otel-overview', 'otel-traces', 'otel-trace-detail'].includes(
                String(query.queryKey[0])
              )
            : false,
  });

  const [controls, setControls] = useState<HTMLDivElement | null>(null);
  const [refresh, setRefresh] = useState(0);
  const [visited, setVisited] = useState<Set<ObservationTab>>(() => new Set([tab]));
  const links = useRef({ ...paths });

  useEffect(() => {
    if (active) {
      links.current[tab] = location.href;
      setVisited((previous) => new Set([...previous, tab]));
    }
  }, [active, tab, location.href]);

  const change = (next: ObservationTab) => onHref(links.current[next]);
  const refreshing = tab === 'debug' ? debugBusy : queryBusy > 0;
  const queryParams = new URLSearchParams(location.href.split('?')[1] ?? '');
  const initialTraceId = queryParams.get('trace') ?? undefined;

  return (
    <section className="ob-workspace obs-shell" hidden={!active}>
      <header className="obs-topbar-strip">
        <nav className="obs-segmented" aria-label="观测中心标签" role="tablist">
          {([
            ['telemetry', 'OTel 链路观测'],
            ['debug', 'Debug'],
            ['models', '模型记录'],
            ['usage', '模型统计'],
          ] as const).map(([id, label]) => (
            <button
              key={id}
              type="button"
              role="tab"
              aria-selected={tab === id}
              onClick={() => change(id)}
            >
              {label}
            </button>
          ))}
        </nav>

        <div className="ob-current-controls" ref={setControls} />

        <div className="obs-topbar-actions">
          <Button variant="outline" onClick={() => onHref('/evaluations')}>
            <FlaskConical /> 评测中心
          </Button>
          <Button
            variant="outline"
            loading={refreshing}
            loadingLabel="刷新中…"
            aria-label="刷新观测中心"
            onClick={() => setRefresh((n) => n + 1)}
          >
            <RefreshCw /> 刷新
          </Button>
        </div>
      </header>

      <div className="ob-content">
        {(visited.has('telemetry') || tab === 'telemetry') && (
          <div className="ob-tab-body obs-tab-host" hidden={tab !== 'telemetry'}>
            <TelemetryObservabilityPanel
              key={JSON.stringify(scope)}
              active={active && tab === 'telemetry'}
              refreshSignal={refresh}
              initialTraceId={initialTraceId}
              onHref={onHref}
            />
          </div>
        )}

        {(visited.has('debug') || tab === 'debug') && (
          <div className="ob-tab-body" hidden={tab !== 'debug'}>
            <OfficialDebug
              key={JSON.stringify(scope)}
              onBusyChange={setDebugBusy}
              embedded
              active={active && tab === 'debug'}
              refreshSignal={refresh}
              onHref={onHref}
            />
          </div>
        )}

        {(visited.has('models') || tab === 'models') && (
          <div className="ob-tab-body" hidden={tab !== 'models'}>
            {records('history', {
              embedded: true,
              active: active && tab === 'models',
              toolbarHost: controls,
              refreshSignal: refresh,
            })}
          </div>
        )}

        {(visited.has('usage') || tab === 'usage') && (
          <div className="ob-tab-body" hidden={tab !== 'usage'}>
            {records('usage', {
              embedded: true,
              active: active && tab === 'usage',
              toolbarHost: controls,
              refreshSignal: refresh,
            })}
          </div>
        )}
      </div>
    </section>
  );
}
