import { readFileSync } from 'node:fs';
import type { IncomingHttpHeaders } from 'node:http';
import { posix } from 'node:path';
import { loadEnv, type Plugin, type ProxyOptions } from 'vite';

interface LocalIdentity {
  platformToken: string;
}

export interface DevBridgeConfig {
  compatibilityApi?: string;
  agentRuntimeApi: string;
  identity: LocalIdentity | null;
  h5Url: string;
}

const DEFAULT_WEB_ORIGIN = 'http://127.0.0.1:5180';
const PLATFORM_ORIGIN = 'http://127.0.0.1:18100';
const RUNTIME_ORIGIN = 'http://127.0.0.1:18108';
const H5_URL = 'http://127.0.0.1:5181/';

// Reject local artifacts before Vite serves a cached module or falls back to index.html.
export function isLocalArtifact(url: string): boolean {
  try {
    const path = posix.normalize(decodeURIComponent(url.split('?', 1)[0]).replaceAll('\\', '/'));
    return /^\/(?:output|\.local)(?:\/|$)/i.test(path)
      || (/^\/@fs\//i.test(path) && /\/(?:output|\.local)(?:\/|$)/i.test(path));
  } catch {
    return true;
  }
}

function loopbackOrigin(value: string, name: string): string {
  const target = URL.parse(value);
  if (!target || target.protocol !== 'http:' || target.hostname !== '127.0.0.1' ||
      target.username || target.password || target.pathname !== '/' ||
      target.search || target.hash || target.port === '0') {
    throw new Error(name + ' must be a loopback HTTP origin, e.g. http://127.0.0.1:18100');
  }
  return target.origin;
}

export function resolveDevBridge(
  command: 'serve' | 'build', mode: string, rootDir: string
): DevBridgeConfig {
  // Only development endpoints come from files. Identity opt-in stays process-only.
  const env = command === 'serve'
    ? loadEnv(mode, rootDir, ['STUDIO_COMPAT_API_URL', 'STUDIO_AGENT_RUNTIME_URL', 'VITE_STUDIO_H5_URL'])
    : {};
  const platform = env.STUDIO_COMPAT_API_URL ?? PLATFORM_ORIGIN;
  const compatibilityApi = platform === '' ? undefined : loopbackOrigin(platform, 'STUDIO_COMPAT_API_URL');
  const agentRuntimeApi = loopbackOrigin(env.STUDIO_AGENT_RUNTIME_URL ?? RUNTIME_ORIGIN, 'STUDIO_AGENT_RUNTIME_URL');
  const h5Url = command === 'serve' ? env.VITE_STUDIO_H5_URL ?? H5_URL : process.env.VITE_STUDIO_H5_URL ?? '';
  if (h5Url) {
    const h5 = URL.parse(h5Url);
    if (!h5 || !['http:', 'https:'].includes(h5.protocol) || h5.origin === DEFAULT_WEB_ORIGIN ||
        h5.pathname !== '/' || h5.username || h5.password || h5.search || h5.hash) {
      throw new Error('VITE_STUDIO_H5_URL must be an H5 origin without path, credentials, query or fragment');
    }
  }

  const identity: LocalIdentity | null =
    command === 'serve' &&
    process.env.STUDIO_ENABLE_CONTROLLED_ENTRY === 'true' &&
    process.env.STUDIO_LOCAL_IDENTITY_FILE
      ? (JSON.parse(
          readFileSync(process.env.STUDIO_LOCAL_IDENTITY_FILE, 'utf8')
        ) as LocalIdentity)
      : null;

  return { compatibilityApi, agentRuntimeApi, identity, h5Url };
}

export function isDevOriginAllowed(headers: IncomingHttpHeaders, localPort: number | undefined): boolean {
  if (headers['sec-fetch-site'] === 'cross-site') return false;
  if (headers.origin === undefined) return true;
  // Use Vite's bound socket, never the caller's Host or forwarded headers.
  if (!localPort) return false;
  return headers.origin === new URL('http://127.0.0.1:' + localPort).origin;
}

export function createSameOriginGuardPlugin(
  compatibilityApi?: string
): Plugin {
  return {
    name: 'local-same-origin-guard',
    configureServer(server) {
      server.middlewares.use((req, res, next) => {
        if (isLocalArtifact(req.url ?? '')) {
          res.statusCode = 404;
          res.setHeader('Cache-Control', 'no-store');
          res.end();
          return;
        }
        if (
          !compatibilityApi &&
          (req.url?.startsWith('/api/') ||
            req.url?.startsWith('/agent/chat_stream/'))
        ) {
          res.statusCode = 503;
          res.setHeader('Content-Type', 'application/json');
          res.end(
            JSON.stringify({
              code: 'PLATFORM_API_UNAVAILABLE',
              message: '服务暂不可用，请稍后重试。',
            })
          );
          return;
        }

        if (
          (req.url?.startsWith('/v2') ||
            req.url?.startsWith('/agent-runtime') ||
            req.url?.startsWith('/api/') ||
            req.url?.startsWith('/agent/chat_stream/')) &&
          !isDevOriginAllowed(req.headers, req.socket.localPort)
        ) {
          res.statusCode = 403;
          res.end('Cross-origin request denied');
          return;
        }

        next();
      });
    },
  };
}

export function createDevProxy({
  compatibilityApi,
  agentRuntimeApi,
  identity,
}: DevBridgeConfig): Record<string, ProxyOptions> {
  const proxy: Record<string, ProxyOptions> = {
    '/agent-runtime': {
      target: agentRuntimeApi,
      timeout: 30_000,
      proxyTimeout: 30_000,
      rewrite: (path: string) => path.replace(/^\/agent-runtime/, ''),
    },
    '/v2': {
      // Never send the controlled test token to an endpoint chosen in a local file.
      target: identity ? PLATFORM_ORIGIN : compatibilityApi ?? PLATFORM_ORIGIN,
      timeout: 95_000,
      proxyTimeout: 90_000,
      configure(proxyServer) {
        if (!identity) return;
        proxyServer.on('proxyReq', (proxyReq, incoming) => {
          if (
            incoming.headers['x-studio-controlled-entry'] === '1' &&
            !incoming.headers.cookie
          ) {
            proxyReq.setHeader(
              'Authorization',
              `Bearer ${identity.platformToken}`
            );
          }
        });
      },
    },
  };

  if (compatibilityApi) {
    proxy['/api'] = { target: compatibilityApi };
    proxy['/agent/chat_stream'] = { target: compatibilityApi };
  }

  return proxy;
}
