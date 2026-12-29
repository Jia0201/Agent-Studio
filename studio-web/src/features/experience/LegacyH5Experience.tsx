import type { H5PreviewAccess, H5PreviewMessage } from '@agent-studio/contracts/h5-control';
import { useEffect, useRef, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import type { MobilePresentation } from '@agent-studio/contracts/legacy/agent/mobile-home';
import {
  AlertCircle,
  ArrowLeft,
  ExternalLink,
  LoaderCircle,
  RefreshCw,
  Smartphone,
} from 'lucide-react';
import { Button, Select } from '@/shared/ui';
import { api, errorText } from '@/shared/api/client';
import { NameText } from '@/shared/ui/NameText';
import './styles/h5-experience.css';
import { commitStudioLocation, currentSearchParams } from '@/router';
import { homeList } from './api/mobileHomeQueries';

type App = { id: string; name: string };

export function h5Url(
  raw: string,
  parentOrigin: string,
  homeId: string,
  applicationId?: string
) {
  const url = new URL(raw);
  const parent = new URL(parentOrigin);
  if (
    !['http:', 'https:'].includes(url.protocol) ||
    url.username ||
    url.password ||
    url.hash ||
    url.origin === parent.origin ||
    [...url.searchParams.keys()].some((key) =>
      /key|token|ticket|secret|auth/i.test(key)
    )
  ) {
    throw new Error('H5 连接配置无效');
  }
  url.searchParams.set('parentOrigin', parentOrigin);
  url.searchParams.set('mode', 'preview');
  url.searchParams.set('home', homeId);
  if (applicationId) url.searchParams.set('application', applicationId);
  return url;
}

export function LegacyH5Experience({
  onHref = (href) => commitStudioLocation(href),
}: {
  onHref?: (href: string) => void;
}) {
  const homeQuery = homeList(useQueryClient());
  const homes = useQuery(homeQuery);
  const applications = useQuery({
    queryKey: ['studio-gallery'],
    queryFn: ({ signal }) =>
      api<{ items: App[]; nextCursor?: string | null }>('/studio/gallery', {
        signal,
      }),
    staleTime: 30_000,
  });

  const [homeId, setHomeId] = useState(
    () => currentSearchParams().get('home') ?? ''
  );
  const [appId, setAppId] = useState(
    () => currentSearchParams().get('application') ?? ''
  );
  const [reload, setReload] = useState(0);
  const [status, setStatus] = useState('waiting');
  const [error, setError] = useState('');
  const [opening, setOpening] = useState(false);
  const [scale, setScale] = useState(1);

  const frame = useRef<HTMLIFrameElement>(null);
  const stageRef = useRef<HTMLDivElement>(null);
  const popup = useRef<Window | null>(null);
  const nonces = useRef(new Set<string>());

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

  const raw = import.meta.env.VITE_STUDIO_H5_URL ?? '';
  const available = (homes.data?.items ?? []).filter(
    (item) => item.publishedVersionId
  );
  const home = available.find((item) => item.id === homeId);

  // The directory includes the latest draft. Only fetch a second document if it differs from publication.
  const needsPublished = !!home && home.versionId !== home.publishedVersionId;
  const published = useQuery({
    queryKey: [
      'mobile-home-published',
      homeId,
      ...homeQuery.queryKey,
      home?.publishedVersionId,
    ],
    enabled: needsPublished,
    queryFn: ({ signal }) =>
      api<MobilePresentation>(
        '/studio/mobile-homes/' + encodeURIComponent(homeId) + '/published',
        { signal }
      ),
    staleTime: 30_000,
    retry: false,
  });

  const presentation = needsPublished
    ? published.data?.document
    : home?.document;
  const fixed = presentation?.applicationId;
  const agents = applications.data?.items ?? [];
  const selectionPending =
    homes.isPending ||
    applications.isPending ||
    (needsPublished && published.isPending);
  const selectionFailure =
    homes.error ?? applications.error ?? (needsPublished ? published.error : null);
  const selectionError = selectionFailure
    ? errorText(selectionFailure)
    : homeId && homes.isSuccess && !home
      ? '该首页不存在、尚未发布或当前账户无权访问。'
      : '';
  const soleChoice =
    agents.length === 1 && !applications.data?.nextCursor ? agents[0].id : '';

  // Keep this selection local. A gallery refresh must not silently switch an existing conversation.
  useEffect(() => {
    if (
      presentation &&
      !fixed &&
      !appId &&
      soleChoice &&
      !selectionPending &&
      !selectionError
    ) {
      setAppId(soleChoice);
    }
  }, [
    presentation,
    fixed,
    appId,
    soleChoice,
    selectionPending,
    selectionError,
  ]);

  const mismatch = !!(fixed && appId && fixed !== appId);
  const selected = agents.find((item) => item.id === (fixed || appId));
  const application = !mismatch && selected ? selected.id : '';

  let url: URL | null = null;
  let configurationError = '';
  try {
    if (raw && home && presentation && application && !selectionError) {
      url = h5Url(raw, window.location.origin, home.id, application);
    }
  } catch (cause) {
    configurationError = (cause as Error).message;
  }

  const href = url?.href ?? '';
  const origin = url?.origin ?? '';

  useEffect(() => {
    setStatus(href ? 'loading' : 'waiting');
    setError('');
    nonces.current.clear();
    popup.current = null;
    setOpening(false);
  }, [href, reload]);

  useEffect(() => {
    if (!href) return;
    let alive = true;
    const controller = new AbortController();
    const deadline = window.setTimeout(() => {
      if (alive) {
        setStatus((current) =>
          current === 'connected' ? current : 'failed'
        );
        setError(
          (current) =>
            current || 'H5 服务连接超时，请检查服务地址或嵌入许可后重试。'
        );
      }
    }, 25000);

    const receive = async (event: MessageEvent) => {
      const target =
        event.source === frame.current?.contentWindow
          ? frame.current.contentWindow
          : event.source === popup.current
            ? popup.current
            : null;
      if (
        !target ||
        event.origin !== origin ||
        event.data?.protocolVersion !== 1 ||
        typeof event.data.nonce !== 'string' ||
        !/^[-a-zA-Z0-9_]{16,100}$/.test(event.data.nonce)
      ) {
        return;
      }
      const data = event.data;
      if (
        data.type === 'agent-studio.h5.connected' &&
        nonces.current.has(data.nonce)
      ) {
        if (target === frame.current?.contentWindow) {
          clearTimeout(deadline);
          setStatus('connected');
          setError('');
        } else {
          setOpening(false);
        }
        return;
      }
      if (
        data.type === 'agent-studio.h5.error' &&
        nonces.current.has(data.nonce)
      ) {
        if (target === frame.current?.contentWindow) {
          clearTimeout(deadline);
          setStatus('failed');
          setError(
            typeof data.message === 'string'
              ? data.message.slice(0, 200)
              : 'H5 登录或加载失败，请重新连接。'
          );
        } else {
          setOpening(false);
          setError('新窗口连接失败，请重试。');
        }
        return;
      }
      if (
        data.type !== 'agent-studio.h5.ready' ||
        nonces.current.has(data.nonce)
      ) {
        return;
      }
      nonces.current.add(data.nonce);
      if (target === frame.current?.contentWindow) setStatus('authorizing');
      try {
        const result = await api<H5PreviewAccess>(
          '/mobile/preview-access',
          {
            method: 'POST',
            body: JSON.stringify({
              homeId: home!.id,
              ...(application ? { applicationId: application } : {}),
              audienceOrigin: origin,
            }),
            signal: controller.signal,
          }
        );
        if (!alive) return;
        const { accessToken, expiresAt, presentation } = result;
        if (!accessToken || !(Date.parse(expiresAt) > Date.now()) || presentation?.homeId !== home!.id)
          throw new Error('预览授权已失效，请重新连接。');
        target.postMessage(
          {
            type: 'agent-studio.h5.preview-access',
            protocolVersion: 1,
            nonce: data.nonce,
            access: { accessToken, expiresAt, presentation },
          } satisfies H5PreviewMessage,
          origin
        );
      } catch (cause) {
        if (!alive) return;
        if (target === frame.current?.contentWindow) {
          clearTimeout(deadline);
          setStatus('failed');
        } else {
          setOpening(false);
        }
        setError(errorText(cause));
      }
    };

    window.addEventListener('message', receive);
    return () => {
      alive = false;
      clearTimeout(deadline);
      controller.abort();
      window.removeEventListener('message', receive);
    };
  }, [href, reload]);

  useEffect(() => {
    if (!opening) return;
    const timer = window.setTimeout(() => {
      setOpening(false);
      setError('新窗口连接超时，请重试。');
    }, 25000);
    return () => clearTimeout(timer);
  }, [opening]);

  const choose = (nextHome: string, nextApp: string) => {
    setHomeId(nextHome);
    setAppId(nextApp);
    const q = new URLSearchParams();
    if (nextHome) q.set('home', nextHome);
    if (nextApp) q.set('application', nextApp);
    commitStudioLocation('/experience' + (q.size ? '?' + q : ''), true);
  };

  const open = () => {
    if (!url) return;
    setError('');
    setOpening(true);
    popup.current = window.open(url.href, '_blank');
    if (!popup.current) {
      setOpening(false);
      setError('浏览器阻止了新窗口，请允许后重试。');
    }
  };

  const failure = selectionError || configurationError || error;
  const [heading, message] = failure
    ? ['连接失败', failure]
    : selectionPending
      ? ['正在读取体验对象', '正在读取已发布首页与智能体…']
      : !raw
        ? ['H5 服务尚未配置', '请配置独立 H5 服务地址。']
        : !home
          ? ['选择体验对象', '选择已发布首页与智能体，预览实际 H5 Chatbot。']
          : fixed && !selected
            ? [
                '首页绑定的智能体不可用',
                '请检查该智能体的发布状态和访问权限，或选择其他首页。',
              ]
            : mismatch
              ? [
                  '智能体与首页不匹配',
                  '此首页已绑定其他智能体，请使用首页绑定的智能体。',
                ]
              : !agents.length
                ? [
                    '暂无已发布智能体',
                    '请先在 Agent 操场发布智能体，再返回这里预览。',
                  ]
                : !application && appId
                  ? ['所选智能体不可用', '请从顶部重新选择已发布的智能体。']
                  : !application
                    ? [
                        '请选择预览智能体',
                        '在顶部选择一个已发布的智能体，即可开始对话。',
                      ]
                    : [
                        status === 'authorizing'
                          ? '正在连接会话'
                          : '正在加载 H5',
                        '正在读取首页、消息与卡片…',
                      ];

  const isLoading =
    !failure &&
    (selectionPending ||
      (Boolean(href) && status !== 'connected'));

  return (
    <section className="h5-experience">
      <header className="h5-toolbar">
        <a
          href="/experience"
          className="h5-back-link"
          onClick={(event) => {
            event.preventDefault();
            onHref('/experience');
          }}
        >
          <ArrowLeft />
          <span>体验列表</span>
        </a>
        <span className="h5-toolbar-divider" aria-hidden="true" />
        <Select
          aria-label="预览首页"
          value={homeId}
          onValueChange={(value) => choose(value, '')}
        >
          <option value="">选择已发布首页</option>
          {available.map((item) => (
            <option key={item.id} value={item.id}>
              {item.id === homeId && presentation
                ? presentation.name
                : item.document.name}
            </option>
          ))}
        </Select>
        <Select
          aria-label="预览智能体"
          value={application}
          disabled={selectionPending || !!fixed || !agents.length}
          onValueChange={(value) => choose(homeId, value)}
        >
          <option value="" disabled>
            {fixed ? '首页绑定的智能体' : '请选择预览智能体'}
          </option>
          {agents.map((item) => (
            <option key={item.id} value={item.id}>
              {item.name}
            </option>
          ))}
        </Select>
        <span className="studio-toolbar-spacer" />
        <Button disabled={!url || opening} onClick={open}>
          <ExternalLink />
          {opening ? '正在打开…' : '在浏览器打开'}
        </Button>
      </header>

      <div className="h5-device-stage">
        <div ref={stageRef} className="h5-device-fit">
          <div
            className="h5-device-scaler"
            style={{
              width: `${Math.round(405 * scale)}px`,
              height: `${Math.round(864 * scale)}px`,
            }}
          >
            <div
              className="h5-device"
              style={{ transform: `scale(${scale})` }}
            >
              <div className="h5-device-screen">
                {href && (
                  <iframe
                    key={href + reload}
                    ref={frame}
                    src={href}
                    title="实际 H5 Chatbot"
                    referrerPolicy="no-referrer"
                    sandbox="allow-scripts allow-same-origin allow-forms allow-downloads"
                    onError={() => {
                      setStatus('failed');
                      setError('H5 服务不可达或禁止嵌入，请重试。');
                    }}
                  />
                )}
                {(!href || status !== 'connected') && (
                  <div
                    className="h5-connection"
                    role={failure ? 'alert' : 'status'}
                  >
                    <div
                      className={`h5-connection-icon${
                        failure ? ' h5-connection-icon--error' : ''
                      }`}
                      aria-hidden="true"
                    >
                      {failure ? (
                        <AlertCircle />
                      ) : isLoading ? (
                        <LoaderCircle className="h5-connection-spin" />
                      ) : (
                        <Smartphone />
                      )}
                    </div>
                    <strong>{heading}</strong>
                    <p>{message}</p>
                    {selectionError ? (
                      <Button
                        onClick={() => {
                          void homes.refetch();
                          void applications.refetch();
                          if (needsPublished) void published.refetch();
                        }}
                      >
                        <RefreshCw />
                        重新读取
                      </Button>
                    ) : failure ? (
                      <Button
                        onClick={() => {
                          setError('');
                          setReload((value) => value + 1);
                        }}
                      >
                        <RefreshCw />
                        重新连接
                      </Button>
                    ) : (
                      mismatch &&
                      selected && (
                        <Button onClick={() => choose(homeId, '')}>
                          使用首页绑定的智能体
                        </Button>
                      )
                    )}
                  </div>
                )}
              </div>
            </div>
          </div>
        </div>
        {presentation && (
          <p className="h5-caption">
            <NameText name={presentation.name} />
            {application && selected && (
              <>
                {' '}
                · <NameText name={selected.name} />
              </>
            )}
          </p>
        )}
      </div>
    </section>
  );
}
