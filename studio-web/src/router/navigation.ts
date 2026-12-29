import { observationDestinations } from './routes/observability.routes';
import { allDestinations, studioPages } from './routes';
import type {
  ObservationTab,
  Route,
  StudioLocation,
  StudioPageId,
} from './types';

export { allDestinations, extraRoutes, studioPages } from './routes';
export type {
  AppRoute,
  ObservationTab,
  Route,
  StudioLocation,
  StudioPage,
  StudioPageId,
} from './types';

export const HOME_HREF = '/home';
export const STUDIO_LOCATION_CHANGE = 'studio:location-change';

type RouteQuery = URLSearchParams | Record<string, string>;

function withQuery(pathname: string, query: RouteQuery = {}): string {
  const params = new URLSearchParams(query);
  // `view` was a legacy selector for agent routes; keep `?view=debug` on `/mcp`.
  if (pathname !== '/mcp') params.delete('view');
  return `${pathname}${params.size ? `?${params}` : ''}`;
}

export function studioHref(page: StudioPageId, query?: RouteQuery): string {
  const target = studioPages.find((item) => item.id === page);
  return withQuery(target?.href ?? HOME_HREF, query);
}

export function agentHref(
  view: string,
  query?: RouteQuery,
  navigationPage?: StudioPageId
): string {
  if (view === 'mobile-preview') return withQuery('/experience', query);
  const scoped = allDestinations.find(
    (item) => item.agentView === view && item.parent === navigationPage
  );
  if (scoped) return withQuery(scoped.href, query);
  if (view === 'memory') return withQuery('/memory', query);
  if (view === 'settings') return withQuery(studioHref('P28'), query);
  const matched = allDestinations.find((item) => item.agentView === view);
  return withQuery(matched?.href ?? studioHref('P04'), query);
}

export function modelHref(route: Route): string {
  if (route === 'history') return observationDestinations.models.href;
  if (route === 'usage') return observationDestinations.usage.href;
  return allDestinations.find((item) => item.route === route)?.href ?? HOME_HREF;
}

export function activeStudioNavigation(page: StudioPageId): StudioPageId {
  return studioPages.find((item) => item.id === page)?.parent ?? page;
}

/**
 * Resolves a History API pathname + search string (e.g. "/agents/trace?application=1")
 * into canonical StudioLocation metadata.
 */
export function readStudioLocation(
  pathnameInput: string,
  searchInput = '',
  vectorEnabled = false
): StudioLocation {
  const qIndex = pathnameInput.indexOf('?');
  const rawPath = qIndex >= 0 ? pathnameInput.slice(0, qIndex) : pathnameInput;
  const inlineQuery = qIndex >= 0 ? pathnameInput.slice(qIndex + 1) : '';
  const rawQuery = searchInput
    ? searchInput.replace(/^\?/, '')
    : inlineQuery;

  const normalizedPath = `/${rawPath.replace(/^\/+/, '').replace(/\/+$/, '')}`;
  const key = normalizedPath.slice(1);
  const params = new URLSearchParams(rawQuery);
  const originalUrl = `${rawPath || '/'}${rawQuery ? `?${rawQuery}` : ''}`;

  const observationAlias = key === 'history' ? observationDestinations.models :
    key === 'usage' ? observationDestinations.usage : key === 'debug' ? observationDestinations.debug : undefined;
  let target =
    allDestinations.find((item) => item.href === normalizedPath) ||
    studioPages.find((item) => item.id === key) ||
    observationAlias || allDestinations.find((item) => item.route === key);

  if (!target) {
    target = studioPages[0];
    for (const name of [...params.keys()]) params.delete(name);
  }

  if (target.route === 'vector' && !vectorEnabled) {
    target = studioPages.find((item) => item.id === 'P03')!;
  }

  if (target.agentView === 'mobile-preview') {
    const href = withQuery('/experience', params);
    return {
      route: 'studio',
      page: 'P17',
      navigationPage: 'P17',
      label: '智能体验',
      group: '体验',
      href,
      agentView: 'applications',
      ...(originalUrl === href ? {} : { canonicalPath: href }),
    };
  }

  const isObservation = target.route !== 'agent' && (target.id === 'P20' || target.parent === 'P20');
  if (isObservation) {
    const legacyTab = params.get('tab');
    params.delete('tab');
    const observationTab: ObservationTab = target.id === 'P20'
      ? (legacyTab && Object.hasOwn(observationDestinations, legacyTab) ? legacyTab as ObservationTab : 'telemetry')
      : target.id === 'observation-models' ? 'models' : target.id === 'observation-usage' ? 'usage' : 'debug';
    const destination = observationDestinations[observationTab];
    const href = withQuery(destination.href, params);
    return {
      route: 'studio',
      page: destination.id,
      navigationPage: 'P20',
      label: destination.label,
      group: '观测与管理',
      href,
      agentView: 'applications',
      observationTab,
      ...(originalUrl === href ? {} : { canonicalPath: href }),
    };
  }

  const href = withQuery(target.href, params);
  return {
    route: target.route ?? 'studio',
    page: target.id,
    navigationPage: target.parent ?? target.id,
    label: target.label,
    group: target.group,
    href,
    agentView: target.agentView ?? 'applications',
    ...(originalUrl === href ? {} : { canonicalPath: href }),
  };
}

export function currentSearchParams(): URLSearchParams {
  if (typeof window === 'undefined') return new URLSearchParams();
  return new URLSearchParams(window.location.search);
}

export function currentPathname(): string {
  if (typeof window === 'undefined') return HOME_HREF;
  return window.location.pathname || HOME_HREF;
}

export function currentFullPath(): string {
  if (typeof window === 'undefined') return HOME_HREF;
  return `${window.location.pathname || HOME_HREF}${window.location.search}`;
}

/**
 * Commits a clean History API navigation and notifies listeners (including React Router sync).
 */
export function commitStudioLocation(href: string, replace = false): void {
  const normalized = href.startsWith('/') ? href : `/${href}`;
  if (typeof window !== 'undefined') {
    const current = `${window.location.pathname}${window.location.search}`;
    if (replace) {
      window.history.replaceState(null, '', normalized);
    } else if (current !== normalized) {
      window.history.pushState(null, '', normalized);
    }
    window.dispatchEvent(
      new CustomEvent(STUDIO_LOCATION_CHANGE, {
        detail: { href: normalized, replace },
      })
    );
  }
}

export function subscribeLocationChange(listener: () => void): () => void {
  if (typeof window === 'undefined') return () => {};
  window.addEventListener('popstate', listener);
  window.addEventListener(STUDIO_LOCATION_CHANGE, listener);
  return () => {
    window.removeEventListener('popstate', listener);
    window.removeEventListener(STUDIO_LOCATION_CHANGE, listener);
  };
}
