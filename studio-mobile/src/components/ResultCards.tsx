import { Component, type CSSProperties, type ReactNode, useEffect, useMemo, useRef, useState, type ComponentProps } from 'react';
import ReactMarkdown, { defaultUrlTransform } from 'react-markdown';
import { isSessionFileUrl } from '@agent-studio/contracts/legacy/agent/sandbox';
import remarkGfm from 'remark-gfm';
import { artworkStyle, bindCardVisual, bindComponentStyles } from '@agent-studio/contracts/a2ui-visual';
import { A2UI_ELEMENT_CONNECTED_EVENT } from '@a2ui/web_core/universal/host';
import '@agent-studio/contracts/a2ui-visual.css';
import {
  A2uiSurface,
  MarkdownComponentContext,
} from '@a2ui/react';
import {
  MessageProcessor,
  RELAXED_VALIDATION,
  type SurfaceModel,
} from '@a2ui/web_core';
import {
  basicCatalog as basicCatalogV1,
  injectBasicCatalogStyles,
} from '@a2ui/web_core/catalogs/basic/v1';
import { basicCatalog as basicCatalogV09 } from '@a2ui/web_core/v0_9/basic_catalog';
import {
  a2uiThemeCssVars,
  formatA2uiUserAction,
  parseA2uiContent,
  type A2uiEnvelope,
} from '@agent-studio/contracts/a2ui';
import type { AgentRunView, ChannelClient } from '@/lib/channel';
import '@/styles/a2ui.css';

const filterSessionFileLinks = (url: string) => isSessionFileUrl(url) ? undefined : defaultUrlTransform(url);

const Plain = ({ text }: { text: string }) => (
  <ReactMarkdown remarkPlugins={[remarkGfm]} skipHtml urlTransform={filterSessionFileLinks}>
    {text}
  </ReactMarkdown>
);

const InlineMarkdown = ({ markdown }: { markdown: string }) => (
  <ReactMarkdown allowedElements={['p', 'em', 'strong', 'code', 'br']} skipHtml unwrapDisallowed>
    {markdown}
  </ReactMarkdown>
);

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
type SurfaceState = { signature: string; surfaces: SurfaceHost[]; error: boolean };

export function A2uiMobileSurfaceBlock({
  messages,
  pending = false,
  onAction,
}: {
  messages: A2uiEnvelope[];
  pending?: boolean;
  onAction?: (followUpText: string) => void;
}) {
  const actionRef = useRef(onAction);
  actionRef.current = onAction;
  const signature = useMemo(() => JSON.stringify(messages), [messages]);

  const [state, setState] = useState<SurfaceState>();
  const current = state?.signature === signature ? state : undefined;
  const fail = () => setState((prev) => prev?.signature === signature
    ? { ...prev, error: true, surfaces: [] } : prev);

  useEffect(() => {
    const processor = new MessageProcessor(
      [basicCatalogV1, basicCatalogV09],
      (payload) => {
        actionRef.current?.(formatA2uiUserAction({
          name: payload.name,
          surfaceId: payload.surfaceId,
          sourceComponentId: payload.sourceComponentId,
          userMessage: payload.userMessage,
          context: payload.context,
        }));
      },
      {
        version: '1.0',
        validationConfig: { ...RELAXED_VALIDATION, allowUnknownElements: false },
      }
    );
    try {
      injectBasicCatalogStyles();
      const errors = processor.processMessagesWithErrors(messages);
      const surfaces = Array.from(processor.getSurfaces().values());
      const error = errors.length > 0 || (!pending && surfaces.some((surface) =>
        !surface.componentsModel.has(surface.rootId) ||
        surface.componentsModel.validateReferences({ rootId: surface.rootId }).length > 0
      ));
      for (const surface of surfaces) surface.onError.subscribe(fail);
      setState({
        signature, error,
        surfaces: surfaces.map((model) => ({ id: model.id, design: model.extensions?.studioCard, model,
          styleRef: bindComponentStyles(model.extensions?.studioCard, A2UI_ELEMENT_CONNECTED_EVENT),
          bind: bindCardVisual(model.extensions?.studioCard, model.dataModel), })),
      });
    } catch {
      setState({ signature, surfaces: [], error: true });
    }
    return () => processor.dispose();
  }, [signature, pending]);

  if (current?.error) {
    return <p className="a2ui-mobile-error" role="alert">卡片暂时无法显示，请让智能体重新生成。</p>;
  }

  const surfaces: SurfaceHost[] = current?.surfaces ?? messages.flatMap(({ createSurface }) => {
    const surface = createSurface as {
      surfaceId?: unknown;
      metadata?: { extensions?: { studioCard?: unknown } };
    } | undefined;
    return typeof surface?.surfaceId === 'string'
      ? [{ id: surface.surfaceId, design: surface.metadata?.extensions?.studioCard }] : [];
  });
  if (!surfaces.length) return pending ? <p role="status">正在动态构建卡片…</p> : null;

  return (
    <MarkdownComponentContext.Provider value={InlineMarkdown}>
      <div className="a2ui-mobile-surfaces" data-a2ui-surfaces={surfaces.length}>
        {surfaces.map((surface, index) => (
          <div
            key={index}
            className="a2ui-mobile-surface a2ui-light studio-card"
            data-surface-id={surface.id}
            ref={surface.styleRef}
            style={artworkStyle(surface.design, a2uiThemeCssVars(undefined, surface.design)) as CSSProperties}
          >
            {surface.bind && <div className="sv-hero" ref={surface.bind} />}
            {surface.model && (
              <SurfaceBoundary onError={fail}>
                <A2uiSurface surface={surface.model as unknown as ComponentProps<typeof A2uiSurface>['surface']} />
              </SurfaceBoundary>
            )}
          </div>
        ))}
        {pending && <p role="status">正在持续更新卡片内容…</p>}
      </div>
    </MarkdownComponentContext.Provider>
  );
}

export function RunReply({
  text,
  onAction,
}: {
  client?: ChannelClient;
  run?: AgentRunView;
  text: string;
  onAction?: (followUpText: string) => void;
}) {
  const parsed = useMemo(() => parseA2uiContent(text), [text]);
  if (!parsed.hasA2ui) return <Plain text={text} />;

  return (
    <div className="a2ui-mobile-reply">
      {parsed.segments.map((segment, index) =>
        segment.kind === 'markdown' ? (
          <Plain key={`md-${index}`} text={segment.text} />
        ) : (
          <A2uiMobileSurfaceBlock
            key={`a2ui-${index}`}
            messages={segment.messages}
            pending={segment.pending}
            onAction={onAction}
          />
        )
      )}
    </div>
  );
}
