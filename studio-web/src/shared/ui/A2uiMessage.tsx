import {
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
import {
  A2uiSurface,
  MarkdownComponentContext,
} from '@a2ui/react';
import {
  MessageProcessor,
  type ActionPayload,
  type ProcessableMessage,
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

let stylesInjected = false;

function ensureA2uiStyles() {
  if (stylesInjected || typeof document === 'undefined') return;
  try {
    injectBasicCatalogStyles();
    stylesInjected = true;
  } catch {
    // Ignore in restricted DOM environments (e.g. non-browser SSR).
  }
}

function A2uiInlineMarkdown({ markdown }: { markdown: string }) {
  return (
    <span className="a2ui-inline-markdown">
      <MarkdownMessage text={markdown} />
    </span>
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

/**
 * Renders one or more A2UI surfaces using the official @a2ui/web_core MessageProcessor
 * and @a2ui/react A2uiSurface renderer with the standard Basic Catalog (v1.0 & v0.9).
 */
export function A2uiSurfaceBlock({
  messages,
  pending = false,
  themeSettings,
  onAction,
  onError,
}: A2uiSurfaceBlockProps) {
  const workspaceTheme = useContext(A2uiThemeContext);
  const themeStyle = useMemo(
    () =>
      a2uiThemeCssVars(
        themeSettings ? { ...workspaceTheme, ...themeSettings } : workspaceTheme
      ) as CSSProperties,
    [workspaceTheme, themeSettings]
  );
  const actionRef = useRef(onAction);
  actionRef.current = onAction;
  const errorRef = useRef(onError);
  errorRef.current = onError;

  const signature = useMemo(() => JSON.stringify(messages), [messages]);

  const { processor, parseError } = useMemo(() => {
    ensureA2uiStyles();
    const errors: string[] = [];
    const instance = new MessageProcessor(
      [basicCatalogV1, basicCatalogV09],
      (payload) => {
        actionRef.current?.(toUserAction(payload), payload);
      },
      {
        version: '1.0',
        reportErrorsOnly: true,
        errorHandler: (err) => {
          const detail =
            typeof err === 'object' && err && 'message' in err
              ? String((err as { message?: unknown }).message ?? 'A2UI 消息校验失败')
              : 'A2UI 消息校验失败';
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

    return { processor: instance, parseError: errors.join('；') };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [signature]);

  useEffect(() => {
    if (parseError) errorRef.current?.(parseError);
  }, [parseError]);

  const renderError = parseError;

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
    if (pending) {
      return (
        <div className="a2ui-surface-pending" role="status">
          正在动态构建 A2UI 卡片…
        </div>
      );
    }
    if (renderError) {
      return (
        <div className="a2ui-surface-error" role="alert">
          A2UI 卡片渲染异常：{renderError}
        </div>
      );
    }
    return null;
  }

  return (
    <MarkdownComponentContext.Provider value={A2uiInlineMarkdown}>
      <div className="a2ui-surface-block" data-a2ui-surfaces={surfaces.length}>
        {surfaces.map((surface) => (
          <div
            key={surface.id}
            className="a2ui-surface-host"
            data-surface-id={surface.id}
            style={themeStyle}
          >
            {mounted ? (
              <A2uiSurface surface={surface as unknown as ComponentProps<typeof A2uiSurface>['surface']} />
            ) : (
              <span className="a2ui-surface-pending">A2UI Surface: {surface.id}</span>
            )}
          </div>
        ))}
        {pending && (
          <div className="a2ui-surface-pending" role="status">
            正在持续更新卡片内容…
          </div>
        )}
        {renderError && (
          <div className="a2ui-surface-error" role="alert">
            部分 A2UI 指令未生效：{renderError}
          </div>
        )}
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
