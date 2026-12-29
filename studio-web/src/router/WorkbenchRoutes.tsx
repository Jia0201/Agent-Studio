import { Suspense, lazy, type ReactNode } from 'react';
import { Navigate, useRoutes, useSearchParams, type RouteObject } from 'react-router';
import type { Actor, Deployment } from '@/shared/api/client';
import { PageLoading } from '@/shared/ui/PageLoading';
import {
  StudioGallery,
} from '@/features/studio/StudioDirectory';
import { StudioHome } from '@/features/studio/StudioHome';
import { evaluationPages } from './routes/observability.routes';
import type { StudioPageId } from './types';

const PromptTemplates = lazy(() =>
  import('@/features/prompts/PromptTemplates').then((m) => ({
    default: m.PromptTemplates,
  }))
);
const Configuration = lazy(() =>
  import('@/features/settings/Configuration').then((m) => ({
    default: m.Configuration,
  }))
);
const StudioSettings = lazy(() =>
  import('@/features/settings/StudioSettings').then((m) => ({
    default: m.StudioSettings,
  }))
);
const TenantWorkspace = lazy(() =>
  import('@/features/settings/TenantWorkspace').then((m) => ({
    default: m.TenantWorkspace,
  }))
);
const TemplatesPage = lazy(() =>
  import('@/features/studio/TemplatesPage').then((m) => ({
    default: m.TemplatesPage,
  }))
);
const CardsPage = lazy(() =>
  import('@/features/experience/CardsPage').then((m) => ({
    default: m.CardsPage,
  }))
);
const H5Experience = lazy(() =>
  import('@/features/experience/H5Experience').then((m) => ({
    default: m.H5Experience,
  }))
);
const MobileHomePage = lazy(() =>
  import('@/features/experience/MobileHomePage').then((m) => ({
    default: m.MobileHomePage,
  }))
);
const KnowledgeActivity = lazy(() => import('@/features/knowledge/KnowledgeActivity'));
const KnowledgeGraph = lazy(() => import('@/features/knowledge/KnowledgeGraph'));
const KnowledgePage = lazy(() => import('@/features/knowledge/KnowledgePage'));
const SkillsPage = lazy(() =>
  import('@/features/resources/SkillsPage').then((m) => ({
    default: m.SkillsPage,
  }))
);
const SkillBuilderPage = lazy(() =>
  import('@/features/resources/skill-builder/SkillBuilderPage')
);
const ToolsPage = lazy(() => import('@/features/resources/tools/ToolsPage'));
const McpPage = lazy(() =>
  import('@/features/resources/McpPage').then((m) => ({
    default: m.McpPage,
  }))
);
const EvalCenterWorkspace = lazy(() =>
  import('@/features/eval/EvalCenterWorkspace').then((m) => ({
    default: m.EvalCenterWorkspace,
  }))
);

const pageFallback = <PageLoading />;

export interface WorkbenchRoutesProps {
  actor: Actor;
  deployments: Deployment[];
  refreshModels: () => Promise<void>;
  notify: (message: string) => void;
  onNavigatePage: (page: StudioPageId) => void;
  onHref: (href: string) => void;
}

function CardEditRoute({ actor, onHref }: Pick<WorkbenchRoutesProps, 'actor' | 'onHref'>) {
  const [searchParams] = useSearchParams();
  return (
    <CardsPage
      editor
      manual={searchParams.get('mode') === 'manual'}
      actor={actor}
      editId={searchParams.get('id') || undefined}
      presetId={searchParams.get('preset') || undefined}
      onHref={onHref}
    />
  );
}

function ResourcePageHost({ children }: { children: ReactNode }) {
  return (
    <section className="agent-studio-feature as-resources-page">
      <div className="as-workspace">
        <main className="as-workspace__main">{children}</main>
      </div>
    </section>
  );
}

function LegacyResourceHost({ children }: { children: ReactNode }) {
  return (
    <section className="studio-legacy-resource-host">
      <div>{children}</div>
    </section>
  );
}

function SettingsRoute() {
  const [params, setParams] = useSearchParams();
  return <StudioSettings selectedTab={params.get('tab') ?? 'profile'} onSelectTab={tab => {
    const next = new URLSearchParams(params);
    if (tab === 'profile') next.delete('tab');
    else next.set('tab', tab);
    setParams(next);
  }}/>;
}

function StudioPageHost({ children }: { children: ReactNode }) {
  return <div className="studio-page-host">{children}</div>;
}

/**
 * Declarative React Router route tree for standard pages.
 * Persistent stateful hosts (Playground, AgentStudioRoute, ObservationWorkspace)
 * are mounted alongside in StudioLayout so unsaved work survives tab switching.
 */
export function WorkbenchRoutes({
  actor,
  deployments,
  refreshModels,
  notify,
  onNavigatePage,
  onHref,
}: WorkbenchRoutesProps) {
  const routes: RouteObject[] = [
    // Home
    { path: '/', element: <Navigate to="/home" replace /> },
    {
      path: '/home',
      element: (
        <StudioPageHost>
          <div className="studio-home-host">
            <StudioHome
              key={JSON.stringify([actor.userId, actor.workspaceId])}
              active
              onNavigate={onNavigatePage}
              onHref={onHref}
              deployments={deployments}
            />
          </div>
        </StudioPageHost>
      ),
    },

    // Explore
    {
      path: '/explore/agents',
      element: (
        <StudioPageHost>
          <StudioGallery onHref={onHref} />
        </StudioPageHost>
      ),
    },
    {
      path: '/explore/agents/detail',
      element: <Navigate to="/explore/agents" replace />,
    },

    // Experience, Mobile Home, Cards, Templates
    {
      path: '/experience',
      element: (
        <StudioPageHost>
          <H5Experience onHref={onHref} />
        </StudioPageHost>
      ),
    },
    {
      path: '/mobile-home',
      element: (
        <StudioPageHost>
          <MobileHomePage
            mode="configure"
            onNavigate={onNavigatePage}
            onHref={onHref}
          />
        </StudioPageHost>
      ),
    },
    {
      path: '/cards',
      element: (
        <StudioPageHost>
          <CardsPage onHref={onHref} />
        </StudioPageHost>
      ),
    },
    {
      path: '/cards/edit',
      element: (
        <StudioPageHost>
          <CardEditRoute actor={actor} onHref={onHref} />
        </StudioPageHost>
      ),
    },
    {
      path: '/templates',
      element: (
        <StudioPageHost>
          <TemplatesPage onHref={onHref} />
        </StudioPageHost>
      ),
    },

    // Resources (Skills & MCP decoupled from AgentStudioRoute!)
    {
      path: '/skills',
      element: (
        <ResourcePageHost>
          <SkillsPage />
        </ResourcePageHost>
      ),
    },
    {
      path: '/skills/builder',
      element: (
        <ResourcePageHost>
          <SkillBuilderPage key={JSON.stringify([actor.userId, actor.workspaceId])} onHref={onHref} />
        </ResourcePageHost>
      ),
    },
    {
      path: '/skills/edit',
      element: (
        <ResourcePageHost>
          <SkillsPage />
        </ResourcePageHost>
      ),
    },
    {
      path: '/mcp',
      element: (
        <ResourcePageHost>
          <McpPage />
        </ResourcePageHost>
      ),
    },
    {
      path: '/mcp/tools',
      element: (
        <ResourcePageHost>
          <McpPage />
        </ResourcePageHost>
      ),
    },
    {
      path: '/tools',
      element: (
        <ResourcePageHost>
          <ToolsPage key={JSON.stringify([actor.userId, actor.workspaceId])} actor={actor} onHref={onHref} />
        </ResourcePageHost>
      ),
    },
    {
      path: '/prompts',
      element: (
        <LegacyResourceHost>
          <PromptTemplates key={JSON.stringify([actor.userId, actor.workspaceId])} actor={actor} onHref={onHref} />
        </LegacyResourceHost>
      ),
    },
    {
      path: '/models',
      element: (
        <LegacyResourceHost>
          <Configuration
            key={JSON.stringify([actor.userId, actor.workspaceId])}
            actor={actor}
            refresh={refreshModels}
            notify={notify}
          />
        </LegacyResourceHost>
      ),
    },
    {
      path: '/memory',
      element: (
        <StudioPageHost>
          <section className="studio-unavailable-page">
            <p role="status">该功能暂未开放</p>
            <button
              className="as-button"
              onClick={() => onNavigatePage('P04')}
            >
              返回 Agent 操场
            </button>
          </section>
        </StudioPageHost>
      ),
    },
    {
      path: '/knowledge',
      element: (
        <StudioPageHost>
          <KnowledgePage key={JSON.stringify([actor.workspaceId, actor.userId])}/>
        </StudioPageHost>
      ),
    },

    {
      path: '/knowledge/test',
      element: <StudioPageHost>
        <KnowledgePage testing key={JSON.stringify([actor.workspaceId, actor.userId, 'test'])}/>
      </StudioPageHost>,
    },
    {
      path: '/knowledge/graph',
      element: <StudioPageHost>
        <KnowledgeGraph key={JSON.stringify([actor.workspaceId, actor.userId])}/>
      </StudioPageHost>,
    },
    ...(['tasks','recalls'] as const).map(kind => ({
      path: '/knowledge/' + kind,
      element: <StudioPageHost>
        <KnowledgeActivity kind={kind} key={JSON.stringify([actor.workspaceId, actor.userId, kind])}/>
      </StudioPageHost>,
    })),

    // Evaluation Center
    ...['/evaluations', ...evaluationPages.map(page => page.href)].map(path => ({
      path,
      element: <StudioPageHost><EvalCenterWorkspace onHref={onHref}/></StudioPageHost>,
    })),

    // Settings & Spaces
    {
      path: '/spaces',
      element: (
        <StudioPageHost>
          <TenantWorkspace />
        </StudioPageHost>
      ),
    },
    {
      path: '/settings',
      element: (
        <StudioPageHost>
          <SettingsRoute />
        </StudioPageHost>
      ),
    },

    // Persistent stateful hosts rendered by StudioLayout render null here
    { path: '/playground/*', element: null },
    { path: '/agents', element: null },
    { path: '/agents/*', element: null },
    { path: '/explore/agents/chat', element: null },
    { path: '/explore/agents/trace', element: null },
    { path: '/explore/agents/context', element: null },
    { path: '/explore/agents/preview', element: <Navigate to="/experience" replace /> },
    { path: '/observability', element: null },
    { path: '/observability/*', element: null },

    // Fallback to home
    { path: '*', element: <Navigate to="/home" replace /> },
  ];

  const element = useRoutes(routes);
  return <Suspense fallback={pageFallback}>{element}</Suspense>;
}
