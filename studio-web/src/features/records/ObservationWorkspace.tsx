import { useEffect, useState, type ReactNode } from 'react';
import { useQueryClient } from '@tanstack/react-query';
import { workbenchScope } from '@/shared/api/workbenchServices';
import type { ObservationTab, StudioLocation } from '@/router';
import './observation-workspace.css';
import { OfficialDebug } from './OfficialDebug';
import { TelemetryObservabilityPanel } from './observability/TelemetryObservabilityPanel';

type RecordOptions = {
  embedded: boolean;
  active: boolean;
  toolbarHost: HTMLElement | null;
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
  const [controls, setControls] = useState<HTMLDivElement | null>(null);
  const [visited, setVisited] = useState<Set<ObservationTab>>(() => new Set([tab]));

  useEffect(() => {
    if (active) {
      setVisited((previous) => new Set([...previous, tab]));
    }
  }, [active, tab]);

  const queryParams = new URLSearchParams(location.href.split('?')[1] ?? '');
  const initialTraceId = tab === 'telemetry' ? queryParams.get('trace') ?? undefined : undefined;

  return (
    <section className="ob-workspace obs-shell" hidden={!active}>
      <header className="studio-content-toolbar obs-topbar-strip">
        <div className="ob-current-controls" data-tab={tab} ref={setControls} />
      </header>

      <div className="ob-content">
        {(visited.has('telemetry') || tab === 'telemetry') && (
          <div className="ob-tab-body obs-tab-host" hidden={tab !== 'telemetry'}>
            <TelemetryObservabilityPanel
              key={JSON.stringify(scope)}
              active={active && tab === 'telemetry'}
              initialTraceId={initialTraceId}
              toolbarHost={controls}
              onHref={onHref}
            />
          </div>
        )}

        {(visited.has('debug') || tab === 'debug') && (
          <div className="ob-tab-body" hidden={tab !== 'debug'}>
            <OfficialDebug
              key={JSON.stringify(scope)}
              searchParams={queryParams}
              embedded
              active={active && tab === 'debug'}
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
            })}
          </div>
        )}

        {(visited.has('usage') || tab === 'usage') && (
          <div className="ob-tab-body" hidden={tab !== 'usage'}>
            {records('usage', {
              embedded: true,
              active: active && tab === 'usage',
              toolbarHost: controls,
            })}
          </div>
        )}
      </div>
    </section>
  );
}
