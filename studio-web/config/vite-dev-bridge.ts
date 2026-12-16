import { readFileSync } from 'node:fs';
import type { Plugin, ProxyOptions } from 'vite';

interface LocalIdentity {
  platformToken: string;
}

export interface DevBridgeConfig {
  compatibilityApi?: string;
  agentRuntimeApi: string;
  observabilityApi: string;
  evalApi: string;
  identity: LocalIdentity | null;
}

const LOOPBACK_ORIGIN = 'http://127.0.0.1:5180';

export function resolveDevBridge(command: 'serve' | 'build'): DevBridgeConfig {
  const compatibilityApi = process.env.STUDIO_COMPAT_API_URL;
  if (compatibilityApi) {
    const target = new URL(compatibilityApi);
    if (
      target.protocol !== 'http:' ||
      target.hostname !== '127.0.0.1' ||
      target.username ||
      target.password ||
      target.pathname !== '/'
    ) {
      throw new Error(
        'Compatibility API must be an explicitly configured loopback HTTP origin'
      );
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

  const agentRuntimeApi =
    process.env.STUDIO_AGENT_RUNTIME_URL || 'http://127.0.0.1:18108';
  const runtimeTarget = new URL(agentRuntimeApi);
  if (
    runtimeTarget.protocol !== 'http:' ||
    runtimeTarget.hostname !== '127.0.0.1' ||
    runtimeTarget.username ||
    runtimeTarget.password
  ) {
    throw new Error(
      'Agent runtime API must be an explicitly configured loopback HTTP origin'
    );
  }

  const observabilityApi =
    process.env.STUDIO_OBSERVABILITY_URL || 'http://127.0.0.1:18116';
  const evalApi =
    process.env.STUDIO_EVAL_URL || 'http://127.0.0.1:18117';
  for (const [label, origin] of [
    ['Observability API', observabilityApi],
    ['Evaluation API', evalApi],
  ] as const) {
    const parsed = new URL(origin);
    if (
      parsed.protocol !== 'http:' ||
      parsed.hostname !== '127.0.0.1' ||
      parsed.username ||
      parsed.password
    ) {
      throw new Error(
        `${label} must be an explicitly configured loopback HTTP origin`
      );
    }
  }

  return { compatibilityApi, agentRuntimeApi, observabilityApi, evalApi, identity };
}

export function createSameOriginGuardPlugin(
  compatibilityApi?: string
): Plugin {
  return {
    name: 'local-same-origin-guard',
    configureServer(server) {
      server.middlewares.use((req, res, next) => {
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
            req.url?.startsWith('/obs-api') ||
            req.url?.startsWith('/eval-api')) &&
          (req.headers['sec-fetch-site'] === 'cross-site' ||
            (req.headers.origin && req.headers.origin !== LOOPBACK_ORIGIN))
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
  observabilityApi,
  evalApi,
  identity,
}: DevBridgeConfig): Record<string, ProxyOptions> {
  const proxy: Record<string, ProxyOptions> = {
    '/agent-runtime': {
      target: agentRuntimeApi,
      timeout: 30_000,
      proxyTimeout: 30_000,
      rewrite: (path: string) => path.replace(/^\/agent-runtime/, ''),
    },
    '/obs-api': {
      target: observabilityApi,
      timeout: 30_000,
      proxyTimeout: 30_000,
      rewrite: (path: string) => path.replace(/^\/obs-api/, ''),
    },
    '/eval-api': {
      target: evalApi,
      timeout: 120_000,
      proxyTimeout: 120_000,
      rewrite: (path: string) => path.replace(/^\/eval-api/, ''),
    },
    '/v2': {
      target: 'http://127.0.0.1:18100',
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
