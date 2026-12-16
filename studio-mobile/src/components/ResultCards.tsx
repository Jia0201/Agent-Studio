import { useEffect, useMemo, useRef, useState, type ComponentProps } from 'react';
import ReactMarkdown, { defaultUrlTransform } from 'react-markdown';
import { isSessionFileUrl } from '@agent-studio/contracts/legacy/agent/sandbox';
import remarkGfm from 'remark-gfm';
import {
  A2uiSurface,
  MarkdownComponentContext,
} from '@a2ui/react';
import {
  MessageProcessor,
  type ProcessableMessage,
  type SurfaceModel,
} from '@a2ui/web_core';
import {
  basicCatalog as basicCatalogV1,
  injectBasicCatalogStyles,
} from '@a2ui/web_core/catalogs/basic/v1';
import { basicCatalog as basicCatalogV09 } from '@a2ui/web_core/v0_9/basic_catalog';
import {
  formatA2uiUserAction,
  parseA2uiContent,
  type A2uiEnvelope,
} from '@agent-studio/contracts/a2ui';
import type { AgentRunView, ChannelClient } from '@/lib/channel';

let stylesInjected = false;

function ensureMobileA2uiStyles() {
  if (stylesInjected || typeof document === 'undefined') return;
  try {
    injectBasicCatalogStyles();
    stylesInjected = true;
  } catch {
    // Ignore in SSR/non-browser environments.
  }
}

const filterSessionFileLinks = (url: string) => isSessionFileUrl(url) ? undefined : defaultUrlTransform(url);

const Plain = ({ text }: { text: string }) => (
  <ReactMarkdown remarkPlugins={[remarkGfm]} skipHtml urlTransform={filterSessionFileLinks}>
    {text}
  </ReactMarkdown>
);

const InlineMarkdown = ({ markdown }: { markdown: string }) => (
  <ReactMarkdown remarkPlugins={[remarkGfm]} skipHtml urlTransform={filterSessionFileLinks}>
    {markdown}
  </ReactMarkdown>
);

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

  const { processor, renderError } = useMemo(() => {
    ensureMobileA2uiStyles();
    const errors: string[] = [];
    const instance = new MessageProcessor(
      [basicCatalogV1, basicCatalogV09],
      (payload) => {
        actionRef.current?.(
          formatA2uiUserAction({
            name: payload.name,
            surfaceId: payload.surfaceId,
            sourceComponentId: payload.sourceComponentId,
            userMessage: payload.userMessage,
            context: payload.context,
          })
        );
      },
      {
        version: '1.0',
        reportErrorsOnly: true,
        errorHandler: (err) => {
          const detail =
            typeof err === 'object' && err && 'message' in err
              ? String((err as { message?: unknown }).message ?? 'A2UI 渲染异常')
              : 'A2UI 渲染异常';
          errors.push(detail);
        },
      }
    );

    if (messages.length > 0) {
      try {
        instance.processMessages(messages as unknown as ProcessableMessage[]);
      } catch (cause) {
        errors.push(cause instanceof Error ? cause.message : 'A2UI 渲染失败');
      }
    }

    return { processor: instance, renderError: errors.join('；') };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [signature]);

  const [mounted, setMounted] = useState(false);
  const [surfaces, setSurfaces] = useState<SurfaceModel[]>(() =>
    Array.from(processor.model.surfacesMap.values())
  );

  useEffect(() => {
    setMounted(true);
    const sync = () => setSurfaces(Array.from(processor.model.surfacesMap.values()));
    sync();
    const createdSub = processor.onSurfaceCreated(sync);
    const deletedSub = processor.onSurfaceDeleted(sync);
    return () => {
      createdSub.unsubscribe();
      deletedSub.unsubscribe();
      processor.dispose();
    };
  }, [processor]);

  if (surfaces.length === 0) {
    if (pending) return <p role="status">正在动态构建卡片…</p>;
    if (renderError) return <p role="alert">卡片渲染异常：{renderError}</p>;
    return null;
  }

  return (
    <MarkdownComponentContext.Provider value={InlineMarkdown}>
      <div className="a2ui-mobile-surfaces" data-a2ui-surfaces={surfaces.length}>
        {surfaces.map((surface) => (
          <div key={surface.id} className="a2ui-mobile-surface" data-surface-id={surface.id}>
            {mounted ? (
              <A2uiSurface surface={surface as unknown as ComponentProps<typeof A2uiSurface>['surface']} />
            ) : (
              <span>A2UI Surface: {surface.id}</span>
            )}
          </div>
        ))}
        {pending && <p role="status">正在持续更新卡片…</p>}
        {renderError && <p role="alert">部分卡片指令未生效：{renderError}</p>}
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
