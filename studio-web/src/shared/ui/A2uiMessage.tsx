import {
  Component,
  createContext,
  memo,
  useContext,
  useEffect,
  useMemo,
  useRef,
  useState,
  type ComponentProps,
  type CSSProperties,
  type ReactNode,
} from 'react';
import { useQuery } from '@tanstack/react-query';
import ReactMarkdown from 'react-markdown';
import { artworkStyle, bindCardVisual, bindComponentStyles } from '@agent-studio/contracts/a2ui-visual';
import { A2UI_ELEMENT_CONNECTED_EVENT } from '@a2ui/web_core/universal/host';
import '@agent-studio/contracts/a2ui-visual.css';
import {
  A2uiSurface,
  MarkdownComponentContext,
} from '@a2ui/react';
import {
  MessageProcessor,
  type ActionPayload,
  NodeResolver,
  peekValue,
  RELAXED_VALIDATION,
  type SurfaceModel,
} from '@a2ui/web_core';
import {
  basicCatalog as basicCatalogV1,
  injectBasicCatalogStyles,
} from '@a2ui/web_core/catalogs/basic/v1';
import { basicCatalog as basicCatalogV09 } from '@a2ui/web_core/v0_9/basic_catalog';
import {
  DEFAULT_A2UI_WORKSPACE_SETTINGS,
  a2uiThemeCssVars,
  isSafeA2uiUrl,
  parseA2uiContent,
  type A2uiEnvelope,
  type A2uiUserAction,
  type A2uiWorkspaceSettings,
} from '@agent-studio/contracts/a2ui';
import { a2uiSettingsQueryKey, fetchA2uiSettings } from '@/shared/api/a2uiApi';
import { MarkdownMessage } from './MarkdownMessage';
import '@/shared/styles/a2ui.css';

export const A2uiThemeContext = createContext<A2uiWorkspaceSettings>(
  DEFAULT_A2UI_WORKSPACE_SETTINGS
);

/** Loads workspace-scoped A2UI theme settings once and propagates them to all A2uiSurface hosts. */
export function A2uiThemeProvider({ children }: { children: ReactNode }) {
  const query = useQuery({
    queryKey: a2uiSettingsQueryKey,
    queryFn: fetchA2uiSettings,
    staleTime: 60_000,
    retry: false,
  });
  const settings = query.data?.settings ?? DEFAULT_A2UI_WORKSPACE_SETTINGS;
  return (
    <A2uiThemeContext.Provider value={settings}>
      {children}
    </A2uiThemeContext.Provider>
  );
}

function A2uiInlineMarkdown({ markdown }: { markdown: string }) {
  return (
    <ReactMarkdown allowedElements={['p', 'em', 'strong', 'code', 'br']} skipHtml unwrapDisallowed>
      {markdown}
    </ReactMarkdown>
  );
}

function toUserAction(payload: ActionPayload): A2uiUserAction {
  return {
    name: payload.name,
    surfaceId: payload.surfaceId,
    sourceComponentId: payload.sourceComponentId,
    userMessage: payload.userMessage,
    context: payload.context,
  };
}

export interface A2uiSurfaceBlockProps {
  messages: A2uiEnvelope[];
  pending?: boolean;
  themeSettings?: Partial<A2uiWorkspaceSettings>;
  onAction?: (action: A2uiUserAction, raw: ActionPayload) => void;
  onError?: (message: string) => void;
}

const renderingFailure = '卡片渲染失败，请检查组件配置。';
const missingRoot = '卡片缺少 root 根组件。';

function createProcessor(onAction?: (event: ActionPayload) => void) {
  return new MessageProcessor([basicCatalogV1, basicCatalogV09], onAction, {
    version: '1.0',
    // A child may arrive in a later update. Check the final graph after all messages.
    validationConfig: { ...RELAXED_VALIDATION, allowUnknownElements: false },
  });
}

const MEDIA_COMPONENTS = new Set(['Image', 'Video', 'AudioPlayer']);
const MEDIA_URL_FIELDS = ['url', 'posterUrl', 'iconUrl', 'src'] as const;

function resolveBoundUrl(surface: SurfaceModel, raw: unknown): string | null {
  if (typeof raw === 'string') return raw;
  if (raw && typeof raw === 'object') {
    const record = raw as Record<string, unknown>;
    const path = typeof record.path === 'string' ? record.path : typeof record['@path'] === 'string' ? record['@path'] : null;
    if (path) {
      const bound = surface.dataModel.get(path);
      return typeof bound === 'string' ? bound : null;
    }
    if (typeof record.literalString === 'string') return record.literalString;
  }
  return null;
}

function validateSurfacePolicy(surface: SurfaceModel, allowedComponents?: readonly string[]): string {
  const allowed = allowedComponents?.length ? new Set(allowedComponents) : null;
  for (const component of surface.componentsModel.values) {
    if (allowed && !allowed.has(component.type)) {
      return '卡片包含当前工作空间未允许的组件类型。';
    }
    if (MEDIA_COMPONENTS.has(component.type)) {
      const props = component.properties as Record<string, unknown> | undefined;
      for (const field of MEDIA_URL_FIELDS) {
        const resolved = resolveBoundUrl(surface, props?.[field]);
        if (resolved !== null && !isSafeA2uiUrl(resolved)) {
          return '卡片包含不安全的媒体链接，已阻止渲染。';
        }
      }
    }
  }
  return '';
}

function loadSurfaces(
  processor: MessageProcessor,
  messages: A2uiEnvelope[],
  pending: boolean,
  allowedComponents?: readonly string[]
) {
  const { error } = processor.processMessagesWithErrors(messages)[0] ?? {};
  if (error) {
    const index = /^\/components\/(\d+)/.exec(error.path ?? '')?.[1];
    const where = index ? `第 ${Number(index) + 1} 个组件` : '卡片';
    if (error.code === 'RECURSION_LIMIT_EXCEEDED') return '卡片存在循环引用或嵌套过深。';
    if (error.code === 'INTEGRITY_ERROR') return '请检查卡片的消息顺序和组件引用。';
    if (error.path?.endsWith('/id')) return `${where}的 ID 无效，请使用字母、数字和下划线，且不要以数字开头。`;
    return `${where}的类型或属性不符合 A2UI 规范。`;
  }
  for (const surface of processor.getSurfaces().values()) {
    const policyError = validateSurfacePolicy(surface, allowedComponents);
    if (policyError) return policyError;
    if (!pending) {
      if (!surface.componentsModel.has(surface.rootId)) return missingRoot;
      if (surface.componentsModel.validateReferences({ rootId: surface.rootId }).length) {
        return '请检查子组件引用，确保所有组件都能从根组件访问。';
      }
    }
  }
  return '';
}

/** Validate a complete draft against the same catalog and binding resolver used by React. */
export function validateA2uiPreview(messages: A2uiEnvelope[], allowedComponents?: readonly string[]): string {
  const processor = createProcessor();
  try {
    const error = loadSurfaces(processor, messages, false, allowedComponents);
    if (error) return error;
    if (!processor.getSurfaces().size) return '请先创建可预览的卡片。';
    for (const surface of processor.getSurfaces().values()) {
      let failed = false;
      const subscription = surface.onError.subscribe(() => { failed = true; });
      const resolver = new NodeResolver(surface);
      try {
        const root = peekValue(resolver.rootNode);
        if (!root || root.isPlaceholder) return missingRoot;
        if (failed) return renderingFailure;
      } finally {
        resolver.dispose();
        subscription.unsubscribe();
      }
    }
    return '';
  } catch {
    return renderingFailure;
  } finally {
    processor.dispose();
  }
}

class SurfaceBoundary extends Component<{ children: ReactNode; onError: () => void }> {
  state = { failed: false };

  static getDerivedStateFromError() { return { failed: true }; }

  componentDidCatch() { this.props.onError(); }

  render() { return this.state.failed ? null : this.props.children; }
}

type SurfaceHost = {
  id: string;
  design?: unknown;
  model?: SurfaceModel;
  bind?: ReturnType<typeof bindCardVisual>;
  styleRef?: ReturnType<typeof bindComponentStyles>;
};
type SurfaceState = { signature: string; surfaces: SurfaceHost[]; error: string };

export function A2uiSurfaceBlock({
  messages,
  pending = false,
  themeSettings,
  onAction,
  onError,
}: A2uiSurfaceBlockProps) {
  const workspaceTheme = useContext(A2uiThemeContext);
  const settings = themeSettings ? { ...workspaceTheme, ...themeSettings } : workspaceTheme;
  const callbacks = useRef({ onAction, onError });
  callbacks.current = { onAction, onError };
  const allowedSignature = useMemo(() => JSON.stringify(settings.allowedComponents ?? null), [settings.allowedComponents]);
  const signature = useMemo(() => JSON.stringify(messages) + '|' + allowedSignature, [messages, allowedSignature]);
  const [state, setState] = useState<SurfaceState>();
  const current = state?.signature === signature ? state : undefined;
  const fail = () => setState((prev) => prev?.signature === signature
    ? { ...prev, error: renderingFailure, surfaces: [] } : prev);

  useEffect(() => {
    // The effect owns its processor. StrictMode can dispose and replay it independently.
    const processor = createProcessor((event) => callbacks.current.onAction?.(toUserAction(event), event));
    try {
      injectBasicCatalogStyles();
      const error = loadSurfaces(processor, messages, pending, settings.allowedComponents);
      const surfaces = error ? [] : Array.from(processor.getSurfaces().values());
      for (const surface of surfaces) surface.onError.subscribe(fail);
      setState({
        signature, error,
        surfaces: surfaces.map((model) => ({ id: model.id, design: model.extensions?.studioCard, model,
          styleRef: bindComponentStyles(model.extensions?.studioCard, A2UI_ELEMENT_CONNECTED_EVENT),
          bind: bindCardVisual(model.extensions?.studioCard, model.dataModel), })),
      });
    } catch {
      setState({ signature, surfaces: [], error: renderingFailure });
    }
    return () => processor.dispose();
    // Equal message payloads must preserve live form values across parent renders.
  }, [signature, pending]);

  useEffect(() => {
    if (current?.error) callbacks.current.onError?.(current.error);
  }, [current?.error]);

  if (current?.error) {
    return <div className="a2ui-surface-error" role="alert">{current.error}</div>;
  }

  // Keep the same server and initial client markup until the SDK is mounted.
  const surfaces: SurfaceHost[] = current?.surfaces ?? messages.flatMap(({ createSurface }) => {
    const surface = createSurface as {
      surfaceId?: unknown;
      metadata?: { extensions?: { studioCard?: unknown } };
    } | undefined;
    return typeof surface?.surfaceId === 'string'
      ? [{ id: surface.surfaceId, design: surface.metadata?.extensions?.studioCard }] : [];
  });
  if (!surfaces.length) {
    return pending ? (
      <div className="a2ui-surface-pending" role="status">正在动态构建 A2UI 卡片…</div>
    ) : null;
  }

  return (
    <MarkdownComponentContext.Provider value={A2uiInlineMarkdown}>
      <div className="a2ui-surface-block" data-a2ui-surfaces={surfaces.length}>
        {surfaces.map((surface, index) => (
          <div
            key={index}
            className="a2ui-surface-host a2ui-light studio-card"
            data-surface-id={surface.id}
            ref={surface.styleRef}
            style={artworkStyle(surface.design, a2uiThemeCssVars(settings, surface.design)) as CSSProperties}
          >
            {surface.bind && <div className="sv-hero" ref={surface.bind} />}
            {surface.model && (
              <SurfaceBoundary onError={fail}>
                <A2uiSurface surface={surface.model as unknown as ComponentProps<typeof A2uiSurface>['surface']} />
              </SurfaceBoundary>
            )}
          </div>
        ))}
        {pending && <div className="a2ui-surface-pending" role="status">正在持续更新卡片内容…</div>}
      </div>
    </MarkdownComponentContext.Provider>
  );
}

export interface A2uiMessageProps {
  text: string;
  disableLinks?: boolean;
  renderMarkdown?: (text: string) => ReactNode;
  onAction?: (action: A2uiUserAction, raw: ActionPayload) => void;
}

/**
 * Renders assistant output containing plain Markdown, A2UI dynamic cards, or mixed prose + cards.
 */
export const A2uiMessage = memo(function A2uiMessage({
  text,
  disableLinks,
  renderMarkdown,
  onAction,
}: A2uiMessageProps) {
  const parsed = useMemo(() => parseA2uiContent(text), [text]);
  const renderText = (chunk: string, key?: string) =>
    renderMarkdown ? (
      <div key={key}>{renderMarkdown(chunk)}</div>
    ) : (
      <MarkdownMessage key={key} text={chunk} disableLinks={disableLinks} />
    );

  if (!parsed.hasA2ui) {
    return renderMarkdown ? <>{renderMarkdown(text)}</> : <MarkdownMessage text={text} disableLinks={disableLinks} />;
  }

  return (
    <div className="a2ui-message-stack">
      {parsed.segments.map((segment, index) =>
        segment.kind === 'markdown' ? (
          renderText(segment.text, `md-${index}`)
        ) : (
          <A2uiSurfaceBlock
            key={`a2ui-${index}`}
            messages={segment.messages}
            pending={segment.pending}
            onAction={onAction}
          />
        )
      )}
    </div>
  );
});
