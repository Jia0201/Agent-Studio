import { Suspense, lazy, useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { useLocation, useNavigate } from 'react-router';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import type { Operation, RunView, Submit } from '@agent-studio/contracts/legacy/index';
import type { AgentView } from '@/features/agents/types';
import { customHomeList } from '@/features/experience/api/mobileHomeQueries';
import { useRuns } from '@/features/playground/useRuns';
import { mcpQuery, skillsQuery } from '@/features/resources/api/directoryQueries';
import { AgentSidebar } from '@/layout/AgentSidebar';
import { StudioHeader, useNarrowViewport } from '@/layout/StudioHeader';
import { A2uiThemeProvider } from '@/shared/ui/A2uiMessage';
import { WorkbenchErrorBoundary } from '@/shared/ui/WorkbenchErrorBoundary';
import {
  STUDIO_LOCATION_CHANGE,
  WorkbenchRoutes,
  agentHref,
  modelHref,
  readStudioLocation,
  studioHref,
  studioPages,
  type Route,
  type StudioPageId,
} from '@/router';
import {
  api,
  type Actor,
  type Deployment,
} from '@/shared/api/client';
import { ENABLE_VECTOR } from '@/shared/config/features';
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogTitle,
  PageLoading,
  RefreshButton,
  StudioQueryError,
} from '@/shared/ui';

const Workbench = lazy(() =>
  import('@/features/playground/Workbench').then((m) => ({
    default: m.Workbench,
  }))
);
const Records = lazy(() =>
  import('@/features/records/Records').then((m) => ({ default: m.Records }))
);
const ObservationWorkspace = lazy(() =>
  import('@/features/records/ObservationWorkspace').then((m) => ({
    default: m.ObservationWorkspace,
  }))
);
const AgentStudioRoute = lazy(() =>
  import('@/features/agents').then((m) => ({ default: m.AgentStudioRoute }))
);

const operationRoute = (operation: Operation): Route =>
  operation === 'chat'
    ? 'chat'
    : operation === 'tts' || operation === 'asr'
      ? 'audio'
      : operation === 'embedding' || operation === 'rerank'
        ? 'vector'
        : operation === 'video'
          ? 'video'
          : 'image';

const moduleFallback = <PageLoading />;

// Keep a visited stateful editor mounted so tab switching preserves unsaved drafts.
function useVisited(active: boolean) {
  const [visited, setVisited] = useState(active);
  useEffect(() => {
    if (active) setVisited(true);
  }, [active]);
  return active || visited;
}

export interface StudioLayoutProps {
  actor: Actor;
  logout: () => void;
  justEntered?: boolean;
}

export function StudioLayout({
  actor,
  logout,
  justEntered = false,
}: StudioLayoutProps) {
  const client = useQueryClient();
  const routerLocation = useLocation();
  const routerNavigate = useNavigate();

  const routeLocation = useMemo(
    () =>
      readStudioLocation(
        routerLocation.pathname,
        routerLocation.search,
        ENABLE_VECTOR
      ),
    [routerLocation.pathname, routerLocation.search]
  );

  const lastSyncedHref = useRef(`${routerLocation.pathname}${routerLocation.search}`);

  // Sync legacy/standalone commitStudioLocation events into React Router state.
  useEffect(() => {
    const syncExternal = (event: Event) => {
      const detail = (event as CustomEvent<{ href?: string; replace?: boolean; fromRouter?: boolean }>)
        .detail;
      if (detail?.fromRouter) return;
      const target =
        detail?.href ?? `${window.location.pathname}${window.location.search}`;
      const current = `${routerLocation.pathname}${routerLocation.search}`;
      if (target && target !== current) {
        lastSyncedHref.current = target;
        void routerNavigate(target, { replace: Boolean(detail?.replace) });
      }
    };
    window.addEventListener(STUDIO_LOCATION_CHANGE, syncExternal);
    return () =>
      window.removeEventListener(STUDIO_LOCATION_CHANGE, syncExternal);
  }, [routerLocation.pathname, routerLocation.search, routerNavigate]);

  // Broadcast React Router navigations back to legacy subscribeLocationChange subscribers.
  useEffect(() => {
    const current = `${routerLocation.pathname}${routerLocation.search}`;
    if (lastSyncedHref.current === current) return;
    lastSyncedHref.current = current;
    window.dispatchEvent(
      new CustomEvent(STUDIO_LOCATION_CHANGE, {
        detail: { href: current, fromRouter: true },
      })
    );
  }, [routerLocation.pathname, routerLocation.search]);

  // Normalize non-canonical paths (e.g. trailing slash or disabled vector route).
  useEffect(() => {
    if (routeLocation.canonicalPath) {
      void routerNavigate(routeLocation.canonicalPath, { replace: true });
    }
  }, [routeLocation.canonicalPath, routerNavigate]);

  const { route, page, navigationPage } = routeLocation;
  const agentView = routeLocation.agentView as AgentView;

  const agentNavigation = useRef<((view: AgentView) => void) | null>(null);
  const registerAgentNavigation = useCallback(
    (handler: ((view: AgentView) => void) | null) => {
      agentNavigation.current = handler;
    },
    []
  );

  const narrow = useNarrowViewport();
  const [sidebarOpen, setSidebarOpen] = useState(() => {
    const saved = localStorage.getItem('studio:sidebar-open');
    return saved === null
      ? !matchMedia('(max-width:820px)').matches
      : saved === 'true' && !matchMedia('(max-width:820px)').matches;
  });
  const [notice, setNotice] = useState('');
  const [restore, setRestore] = useState<{
    conversationId: string;
    runs: RunView[];
    nonce: number;
  }>();
  const [replay, setReplay] = useState<{ snapshot: Submit; nonce: number }>();
  const [inspect, setInspect] = useState<{
    run: RunView;
    attemptId?: string;
    nonce: number;
  }>();
  const { runs, upsert, reconnecting } = useRuns();

  const working = ['chat', 'text', 'image', 'audio', 'video', 'decision', 'vector'].includes(
    route
  );
  const showModelWorkbench = useVisited(working);
  const showAgentWorkbench = useVisited(route === 'agent');
  const observing = route === 'studio' && navigationPage === 'P20';
  const showObservation = useVisited(observing);
  const needsModelFilters =
    observing &&
    (routeLocation.observationTab === 'usage' ||
      routeLocation.observationTab === 'models');

  const deployments = useQuery({
    queryKey: ['deployments'],
    enabled: working || needsModelFilters,
    queryFn: () => api<Deployment[]>('/deployments'),
  });
  const modelVisible = working && deployments.isSuccess;
  const deploymentError = deployments.isError ? (
    <StudioQueryError
      error={deployments.error}
      retry={() => deployments.refetch()}
      busy={deployments.isFetching}
      label="重新加载配置"
    />
  ) : null;

  const navigateHref = useCallback(
    (href: string) => {
      const normalized = href.startsWith('/') ? href : `/${href}`;
      const proceed = () => {
        const next = readStudioLocation(normalized, '', ENABLE_VECTOR);
        void routerNavigate(next.href);
        if (matchMedia('(max-width:820px)').matches) setSidebarOpen(false);
      };
      const event = new CustomEvent('studio:before-navigate', {
        cancelable: true,
        detail: { href: normalized, proceed },
      });
      if (window.dispatchEvent(event)) proceed();
    },
    [routerNavigate]
  );

  const navigate = useCallback(
    (next: Route) =>
      navigateHref(
        modelHref(next === 'vector' && !ENABLE_VECTOR ? 'chat' : next)
      ),
    [navigateHref]
  );

  const navigateAgent = useCallback(
    (view: AgentView, params?: URLSearchParams, owner?: StudioPageId) => {
      navigateHref(agentHref(view, params, owner));
    },
    [navigateHref]
  );

  const navigatePage = useCallback(
    (target: StudioPageId) => {
      const item = studioPages.find((candidate) => candidate.id === target);
      if (!item) return;
      const next = readStudioLocation(item.href, '', ENABLE_VECTOR);
      if (next.route === 'agent' && agentNavigation.current) {
        agentNavigation.current(next.agentView as AgentView);
        return;
      }
      navigateHref(item.href);
    },
    [navigateHref]
  );

  useEffect(() => {
    document.title = `${routeLocation.label} · AgentStudio`;
  }, [routeLocation.label]);
  useEffect(() => {
    if (!narrow) localStorage.setItem('studio:sidebar-open', String(sidebarOpen));
  }, [sidebarOpen, narrow]);
  useEffect(() => {
    if (narrow) setSidebarOpen(false);
  }, [narrow]);
  useEffect(() => {
    if (!notice) return;
    const timeout = setTimeout(() => setNotice(''), 5000);
    return () => clearTimeout(timeout);
  }, [notice]);

  const refresh = async () => {
    await client.invalidateQueries({ queryKey: ['deployments'] });
  };

  const lastModelRoute = useRef<Route>('chat');
  if (working) lastModelRoute.current = route as Route;
  const environment =
    actor.environment === 'test'
      ? '测试环境'
      : actor.environment === 'production'
        ? '正式环境'
        : '开发环境';

  const topbar = {
    sidebarOpen: true,
    openSidebar: () => setSidebarOpen(true),
    environment: '',
    mockEnabled: false,
  };

  const prefetchDirectory = (target: StudioPageId) => {
    if (target === 'P13') void client.prefetchQuery(skillsQuery(client));
    if (target === 'P15') void client.prefetchQuery(mcpQuery(client));
    if (target === 'P18') void client.prefetchQuery(customHomeList(client));
  };

  const sidebar = (
    <AgentSidebar
      onDirectoryIntent={prefetchDirectory}
      page={
        route === 'agent'
          ? navigationPage
          : page === 'skill-builder' ||
              navigationPage === 'P20' ||
              navigationPage === 'P22' ||
              navigationPage === 'evaluations'
            ? page
            : navigationPage
      }
      expand={() => setSidebarOpen(true)}
      onNavigate={navigatePage}
      close={() => setSidebarOpen(false)}
      expanded={sidebarOpen}
    />
  );

  return (
    <div
      className={`studio-shell ${sidebarOpen ? 'studio-sidebar-open' : 'studio-sidebar-collapsed'} ${justEntered ? 'studio-shell--entering' : ''}`}
    >
      {narrow ? (
        <Dialog open={sidebarOpen} onOpenChange={setSidebarOpen}>
          <DialogContent
            className="studio-mobile-sidebar"
            onOpenAutoFocus={(event) => {
              event.preventDefault();
              document
                .querySelector<HTMLAnchorElement>(
                  '.studio-mobile-sidebar .studio-sidebar-brand>a'
                )
                ?.focus();
            }}
          >
            <DialogTitle className="sr-only">工作台导航</DialogTitle>
            <DialogDescription className="sr-only">
              选择页面后关闭侧边栏；不会停止正在运行的任务。
            </DialogDescription>
            {sidebar}
          </DialogContent>
        </Dialog>
      ) : (
        sidebar
      )}
      <div className="studio-workspace">
        <StudioHeader
          actor={actor}
          page={page}
          routeLocation={routeLocation}
          sidebarOpen={sidebarOpen}
          toggleSidebar={() => setSidebarOpen((value) => !value)}
          logout={logout}
          onNavigate={navigatePage}
          onHref={navigateHref}
        />
        <A2uiThemeProvider>
        <div className="studio-page-viewport">
          <WorkbenchErrorBoundary routeKey={routerLocation.key}>
            <WorkbenchRoutes
              actor={actor}
              deployments={deployments.data ?? []}
              refreshModels={refresh}
              notify={setNotice}
              onNavigatePage={navigatePage}
              onHref={navigateHref}
            />
          </WorkbenchErrorBoundary>
          {working && (deployments.isPending ? moduleFallback : deploymentError)}
          <Suspense fallback={modelVisible || observing || route === 'agent' ? moduleFallback : null}>
            {showModelWorkbench && deployments.data && <WorkbenchErrorBoundary active={modelVisible} routeKey={routerLocation.key}>
              <div className="studio-model-host" hidden={!modelVisible}>
                <div className="workbench-host">
                  <Workbench
                    modalities={
                      <nav
                        className="studio-modality-tabs"
                        aria-label="模型实验类型"
                      >
                        {(
                          [
                            ['chat', '语言'],
                            ['text', '视觉'],
                            ['image', '图像'],
                            ['audio', '音频'],
                            ['video', '视频'],
                            ['decision', '决策 JEV'],
                          ] as const
                        ).map(([id, label]) => (
                          <button
                            type="button"
                            key={id}
                            aria-current={route === id ? 'page' : undefined}
                            onClick={() => navigate(id)}
                          >
                            {label}
                          </button>
                        ))}
                      </nav>
                    }
                    route={lastModelRoute.current}
                    visible={modelVisible}
                    isAdmin={actor.role === 'admin'}
                    sidebarOpen
                    environment=""
                    onOpenSidebar={() => setSidebarOpen(true)}
                    role={actor.role === 'admin' ? '管理员' : '成员'}
                    mockEnabled={false}
                    deployments={deployments.data}
                    runs={runs}
                    upsert={upsert}
                    reconnecting={reconnecting}
                    notify={setNotice}
                    restore={restore}
                    replay={replay}
                    inspect={inspect}
                    onConfigure={() => navigate('models')}
                  />
                </div>
              </div>
            </WorkbenchErrorBoundary>}
            {showObservation && <WorkbenchErrorBoundary active={observing} routeKey={routerLocation.key}>
              <ObservationWorkspace
                active={observing}
                location={routeLocation}
                onHref={navigateHref}
                records={(recordRoute, options) => (
                  <Records
                    {...options}
                    topbar={topbar}
                    route={recordRoute}
                    deployments={deployments.data ?? []}
                    deploymentError={needsModelFilters && recordRoute === 'usage' && deployments.isError ? (
                      <RefreshButton onRefresh={() => deployments.refetch()} busy={deployments.isFetching}
                        label="重新加载模型筛选" />
                    ) : null}
                    notify={setNotice}
                    onRestore={(id, loaded) => {
                      upsert(loaded);
                      setRestore({
                        conversationId: id,
                        runs: loaded,
                        nonce: Date.now(),
                      });
                      navigate('chat');
                    }}
                    onReplay={(snapshot) => {
                      setReplay({ snapshot, nonce: Date.now() });
                      navigate(
                        snapshot.operation === 'chat'
                          ? 'text'
                          : snapshot.operation === 'tts' ||
                              snapshot.operation === 'asr'
                            ? 'audio'
                            : snapshot.operation === 'embedding' ||
                                snapshot.operation === 'rerank'
                              ? 'vector'
                              : snapshot.operation === 'video'
                                ? 'video'
                                : 'image'
                      );
                    }}
                    onInspect={(run, attemptId) => {
                      upsert([run]);
                      setInspect({ run, attemptId, nonce: Date.now() });
                      navigate(
                        ENABLE_VECTOR ||
                          !['embedding', 'rerank'].includes(
                            run.snapshot.operation
                          )
                          ? operationRoute(run.snapshot.operation)
                          : 'text'
                      );
                    }}
                  />
                )}
              />
            </WorkbenchErrorBoundary>}
            {showAgentWorkbench && <WorkbenchErrorBoundary active={route === 'agent'} routeKey={routerLocation.key}>
              <div
                className="agent-workbench-host"
                hidden={route !== 'agent'}
              >
                <AgentStudioRoute
                  active={route === 'agent'}
                  sidebarOpen
                  openSidebar={() => setSidebarOpen(true)}
                  view={agentView}
                  navigationPage={navigationPage}
                  onBackToModule={() => navigateHref(studioHref(navigationPage))}
                  onViewChange={navigateAgent}
                  workspaceName={actor.workspaceName}
                  environment={environment}
                  registerNavigation={registerAgentNavigation}
                />
              </div>
            </WorkbenchErrorBoundary>}
          </Suspense>
        </div>
        </A2uiThemeProvider>
      </div>
      {notice && (
        <div className="toast" role="status">
          {notice}
        </div>
      )}
    </div>
  );
}
