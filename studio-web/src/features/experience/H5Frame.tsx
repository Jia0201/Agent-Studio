import {
  forwardRef,
  useEffect,
  useImperativeHandle,
  useRef,
  useState,
} from 'react';
import {
  AlertCircle,
  LoaderCircle,
  RefreshCw,
  Smartphone,
} from 'lucide-react';
import { Button } from '@/shared/ui';
import type { H5Command, H5Notice, H5PreviewAccess, H5PreviewMessage } from '@agent-studio/contracts/h5-control';
import { isH5Command, isH5SessionId } from '@agent-studio/contracts/h5-control';
import { errorText } from '@/shared/api/client';
import './styles/h5-experience.css';

const uuid =
  /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

export function isH5Notice(value: unknown): value is H5Notice {
  if (!value || typeof value !== 'object' || Array.isArray(value)) return false;
  const v = value as Record<string, unknown>;
  if (
    v.protocolVersion !== 1 ||
    typeof v.nonce !== 'string' ||
    !/^[A-Za-z0-9_-]{16,128}$/.test(v.nonce)
  ) {
    return false;
  }
  const keys = ['type', 'protocolVersion', 'nonce'];
  if (v.type === 'agent-studio.h5.ack') {
    keys.push('requestId', 'status', 'code');
    if (
      typeof v.requestId !== 'string' ||
      !/^[A-Za-z0-9_-]{1,64}$/.test(v.requestId) ||
      !['ok', 'rejected'].includes(String(v.status)) ||
      (v.code !== undefined && typeof v.code !== 'string')
    ) {
      return false;
    }
  } else if (v.type === 'agent-studio.h5.session-changed') {
    keys.push('sessionId');
    if (
      v.sessionId !== null &&
      !isH5SessionId(v.sessionId)
    ) {
      return false;
    }
  } else if (v.type === 'agent-studio.h5.run-changed') {
    keys.push('sessionId', 'runId', 'status');
    if (
      !isH5SessionId(v.sessionId) ||
      (v.runId !== null &&
        (typeof v.runId !== 'string' ||
          v.runId.length < 1 ||
          v.runId.length > 128)) ||
      (v.status !== undefined &&
        (typeof v.status !== 'string' || v.status.length > 64))
    ) {
      return false;
    }
  } else if (v.type === 'agent-studio.h5.authorization-expired') {
    keys.push('code');
    if (typeof v.code !== 'string' || v.code.length > 128) return false;
  } else {
    return false;
  }
  return Object.keys(v).every((key) => keys.includes(key));
}

export function previewUrl(raw: string, id: string, parentOrigin: string) {
  const url = new URL(raw);
  const parent = new URL(parentOrigin);
  if (
    !['http:', 'https:'].includes(url.protocol) ||
    url.username ||
    url.password ||
    url.search ||
    url.hash ||
    url.origin === parent.origin ||
    !uuid.test(id)
  ) {
    throw new Error('H5 连接配置无效');
  }
  url.pathname =
    url.pathname.replace(/\/?$/, '/') + 'preview/' + encodeURIComponent(id);
  url.searchParams.set('parentOrigin', parentOrigin);
  return url.href;
}

export type H5FrameHandle = {
  command: (
    type: 'new-session' | 'select-session',
    sessionId?: string
  ) => Promise<void>;
  open: () => void;
  reconnect: () => void;
};

type Props = {
  href: string;
  reason?: string;
  previewAccess: (
    audience: string,
    signal: AbortSignal
  ) => Promise<{ access: H5PreviewAccess; revision: string }>;
  onNotice?: (notice: H5Notice) => void;
  onConnected?: (connected: boolean, revision?: string) => void;
  onError?: (message: string) => void;
};

export const H5Frame = forwardRef<H5FrameHandle, Props>(function H5Frame(
  { href, reason, previewAccess, onNotice, onConnected, onError },
  ref
) {
  const frame = useRef<HTMLIFrameElement>(null);
  const stageRef = useRef<HTMLDivElement>(null);
  const popup = useRef<Window | null>(null);
  const callbacks = useRef({ previewAccess, onNotice, onConnected, onError });
  callbacks.current = { previewAccess, onNotice, onConnected, onError };

  const connection = useRef<{ source: Window; nonce: string } | null>(null);
  const commands = useRef(
    new Map<
      string,
      {
        resolve: () => void;
        reject: (error: Error) => void;
        timer: ReturnType<typeof setTimeout>;
      }
    >()
  );

  const [generation, setGeneration] = useState(0);
  const [status, setStatus] = useState('loading');
  const [message, setMessage] = useState('');
  const [scale, setScale] = useState(1);
  const origin = href ? new URL(href).origin : '';

  // 始终以真实 393x852 渲染 H5 iframe，按容器尺寸等比缩放整个手机框，避免窄视口挤歪/裁切 H5 内部布局。
  useEffect(() => {
    const host = stageRef.current;
    if (!host || typeof ResizeObserver === 'undefined') return;
    const DEVICE_W = 405;
    const DEVICE_H = 864;
    const update = () => {
      const { clientWidth, clientHeight } = host;
      if (clientWidth <= 0 || clientHeight <= 0) return;
      const next = Math.min(1, clientWidth / DEVICE_W, clientHeight / DEVICE_H);
      setScale(Math.max(0.45, Math.round(next * 1000) / 1000));
    };
    update();
    const observer = new ResizeObserver(update);
    observer.observe(host);
    return () => observer.disconnect();
  }, []);

  const rejectCommands = (text: string) => {
    for (const request of commands.current.values()) {
      clearTimeout(request.timer);
      request.reject(new Error(text));
    }
    commands.current.clear();
  };

  useImperativeHandle(
    ref,
    () => ({
      reconnect: () => setGeneration((value) => value + 1),
      open: () => {
        if (!href) return;
        popup.current = window.open(href, '_blank');
        if (!popup.current) {
          callbacks.current.onError?.('浏览器阻止了新窗口，请允许后重试。');
        }
      },
      command: (type, sessionId) =>
        new Promise<void>((resolve, reject) => {
          const connected = connection.current;
          if (!connected) {
            reject(new Error('H5 尚未连接，请连接后重试。'));
            return;
          }
          const requestId = crypto.randomUUID();
          const base = {
            protocolVersion: 1 as const,
            nonce: connected.nonce,
            requestId,
          };
          const value =
            type === 'new-session'
              ? { ...base, type: 'agent-studio.h5.new-session' as const }
              : {
                  ...base,
                  type: 'agent-studio.h5.select-session' as const,
                  sessionId,
                };
          if (!isH5Command(value)) {
            reject(new Error('会话控制标识无效。'));
            return;
          }
          const timer = setTimeout(() => {
            commands.current.delete(requestId);
            reject(new Error('会话切换超时，请重新连接。'));
          }, 25000);
          commands.current.set(requestId, { resolve, reject, timer });
          connected.source.postMessage(value satisfies H5Command, origin);
        }),
    }),
    [href, origin]
  );

  useEffect(() => {
    connection.current = null;
    setStatus('loading');
    setMessage('');
    callbacks.current.onConnected?.(false);
    rejectCommands('预览连接已更换。');
    if (!href) return;

    let alive = true;
    const handshakes = new Map<Window, string>();
    let frameRevision: string | undefined;
    const abort = new AbortController();
    const experienceId = new URL(href).pathname.split('/').pop();
    const requestAccess = () => callbacks.current.previewAccess(origin, abort.signal);
    // Load the iframe and its access in parallel. StrictMode discards the first mount.
    let pending: ReturnType<typeof requestAccess> | undefined;
    queueMicrotask(() => {
      if (!alive) return;
      pending = requestAccess();
      // A ready message can arrive after the request has already failed.
      void pending.catch(() => {});
    });
    const deadline = setTimeout(() => {
      pending = undefined;
      if (alive && !connection.current) {
        setStatus('failed');
        setMessage('H5 服务连接超时，请重新连接。');
      }
    }, 25000);

    const receive = async (event: MessageEvent) => {
      const source =
        event.source === frame.current?.contentWindow
          ? frame.current.contentWindow
          : event.source === popup.current
            ? popup.current
            : null;
      if (!source || event.origin !== origin || event.data?.protocolVersion !== 1)
        return;

      const data = event.data;
      const isFrame = source === frame.current?.contentWindow;

      if (data.type === 'agent-studio.h5.ready') {
        if (
          data.experienceId !== experienceId ||
          typeof data.nonce !== 'string' ||
          !/^[A-Za-z0-9_-]{16,128}$/.test(data.nonce) ||
          handshakes.get(source) === data.nonce
        ) {
          return;
        }
        handshakes.set(source, data.nonce);
        if (isFrame) {
          setStatus('loading');
          connection.current = null;
          callbacks.current.onConnected?.(false);
        }
        try {
          const request = isFrame && pending ? pending : requestAccess();
          if (isFrame) pending = undefined;
          const { access, revision } = await request;
          if (!alive || handshakes.get(source) !== data.nonce) return;
          if (access.experienceId !== experienceId || !access.accessToken ||
              !(Date.parse(access.expiresAt) > Date.now()) || !access.presentation?.document) {
            throw new Error('预览授权已失效，请重新连接。');
          }
          if (isFrame) frameRevision = revision;
          const { accessToken, expiresAt, presentation } = access;
          source.postMessage({
            type: 'agent-studio.h5.preview-access',
            protocolVersion: 1,
            nonce: data.nonce,
            access: { experienceId, accessToken, expiresAt, presentation },
          } satisfies H5PreviewMessage, origin);
        } catch (cause) {
          if (handshakes.get(source) !== data.nonce) return;
          if (!alive) return;
          const text = errorText(cause);
          if (isFrame) {
            setStatus('failed');
            setMessage(text);
            clearTimeout(deadline);
          }
          else callbacks.current.onError?.(text);
        }
        return;
      }

      if (!handshakes.has(source) || handshakes.get(source) !== data.nonce) return;

      if (data.type === 'agent-studio.h5.connected') {
        if (isFrame) {
          connection.current = { source, nonce: data.nonce };
          clearTimeout(deadline);
          setStatus('connected');
          setMessage('');
          callbacks.current.onConnected?.(true, frameRevision);
        }
        return;
      }

      if (data.type === 'agent-studio.h5.error') {
        if (isFrame) {
          connection.current = null;
          callbacks.current.onConnected?.(false);
          rejectCommands('H5 连接失败。');
          clearTimeout(deadline);
          setStatus('failed');
          setMessage('预览授权或加载失败，请重新连接。');
        }
        else callbacks.current.onError?.('预览连接失败，请重新连接。');
        return;
      }

      if (!isFrame || !isH5Notice(data)) return;

      if (data.type === 'agent-studio.h5.ack') {
        const request = commands.current.get(data.requestId);
        if (request) {
          clearTimeout(request.timer);
          commands.current.delete(data.requestId);
          if (data.status === 'ok') request.resolve();
          else
            request.reject(
              new Error('当前无法切换会话，请先完成或核对手机中的提交。')
            );
        }
      }

      if (data.type === 'agent-studio.h5.authorization-expired') {
        connection.current = null;
        setStatus('failed');
        setMessage('预览授权已失效，请重新连接。');
        callbacks.current.onConnected?.(false);
        rejectCommands('预览授权已失效。');
      }

      callbacks.current.onNotice?.(data);
    };

    window.addEventListener('message', receive);
    return () => {
      alive = false;
      abort.abort();
      clearTimeout(deadline);
      window.removeEventListener('message', receive);
      connection.current = null;
      rejectCommands('预览连接已关闭。');
    };
  }, [href, origin, generation]);

  const isFailed = Boolean(message);
  const isLoading = Boolean(href) && !isFailed && status !== 'connected';
  const scaledWidth = Math.round(405 * scale);
  const scaledHeight = Math.round(864 * scale);

  return (
    <div ref={stageRef} className="h5-device-fit">
      <div
        className="h5-device-scaler"
        style={{ width: `${scaledWidth}px`, height: `${scaledHeight}px` }}
      >
        <div
          className="h5-device"
          style={{ transform: `scale(${scale})` }}
        >
          <div className="h5-device-screen">
            {href && (
              <iframe
                key={href + generation}
                ref={frame}
                src={href}
                title="实际 H5 Chatbot"
                referrerPolicy="no-referrer"
                sandbox="allow-scripts allow-same-origin allow-forms allow-downloads"
                onError={() => {
                  connection.current = null;
                  callbacks.current.onConnected?.(false);
                  rejectCommands('H5 服务不可达。');
                  setStatus('failed');
                  setMessage('H5 服务不可达或不允许嵌入。');
                }}
              />
            )}
            {(!href || status !== 'connected') && (
              <div className="h5-connection" role={isFailed ? 'alert' : 'status'}>
                <div
                  className={`h5-connection-icon${
                    isFailed ? ' h5-connection-icon--error' : ''
                  }`}
                  aria-hidden="true"
                >
                  {isFailed ? (
                    <AlertCircle />
                  ) : isLoading ? (
                    <LoaderCircle className="h5-connection-spin" />
                  ) : (
                    <Smartphone />
                  )}
                </div>
                <strong>
                  {isFailed
                    ? '连接失败'
                    : !href
                      ? '预览尚未就绪'
                      : '正在加载预览'}
                </strong>
                {(message || reason) && <p>{message || reason}</p>}
                {href && isFailed && (
                  <Button onClick={() => setGeneration((value) => value + 1)}>
                    <RefreshCw />
                    重新连接
                  </Button>
                )}
              </div>
            )}
          </div>
        </div>
      </div>
    </div>
  );
});
