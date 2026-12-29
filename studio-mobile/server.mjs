// Production entry for the built H5. No Studio cookies or management endpoints are proxied.
import { createServer, request as httpRequest } from 'node:http';
import { request as httpsRequest } from 'node:https';
import { readFile, realpath } from 'node:fs/promises';
import { dirname, extname, join, sep } from 'node:path';
import { fileURLToPath } from 'node:url';
import { entryHeaders, parseStrictPath } from './src/lib/entry-headers.ts';
import { allowedParentOrigins } from './src/lib/protocol.ts';
import { serviceUnavailable } from './src/lib/feedback.ts';

const root = dirname(fileURLToPath(import.meta.url));
const dist = await realpath(join(root, 'dist'));
const target = new URL(
  process.env.STUDIO_MOBILE_API_TARGET ?? 'http://127.0.0.1:18100'
);
const policy = entryHeaders(
  target.href,
  allowedParentOrigins(
    process.env.STUDIO_PARENT_ORIGINS ?? 'http://127.0.0.1:5180'
  )
);

const MIME_TYPES = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.txt': 'text/plain; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.jpg': 'image/jpeg',
  '.woff2': 'font/woff2',
};

const HOP_BY_HOP_REQUEST_HEADERS = [
  'cookie',
  'host',
  'connection',
  'keep-alive',
  'te',
  'trailer',
  'transfer-encoding',
  'proxy-authenticate',
  'proxy-authorization',
  'proxy-connection',
  'upgrade',
  'forwarded',
  'x-forwarded-for',
  'x-forwarded-host',
  'x-forwarded-proto',
  'x-real-ip',
];

const HOP_BY_HOP_RESPONSE_HEADERS = [
  'set-cookie',
  'connection',
  'keep-alive',
  'proxy-authenticate',
  'te',
  'trailer',
  'transfer-encoding',
  'upgrade',
];

function stripHopByHop(headers, staticList) {
  const connection = headers.connection;
  const nominated = typeof connection === 'string'
    ? connection.split(',').map((name) => name.trim().toLowerCase()).filter(Boolean)
    : [];
  for (const name of [...staticList, ...nominated]) {
    delete headers[name];
  }
}

const server = createServer((req, res) => {
  void policy(req, res, () => void handle(req, res));
});

async function handle(req, res) {
  try {
    const parsed = parseStrictPath(req.url);
    if (!parsed) {
      res.writeHead(400);
      res.end();
      return;
    }
    const { pathname, search } = parsed;

    if (pathname.startsWith('/api/mobile/')) {
      const decoded = decodeURIComponent(pathname);
      if (!decoded.startsWith('/api/mobile/')) {
        res.writeHead(400);
        res.end();
        return;
      }
      const headers = { ...req.headers };
      stripHopByHop(headers, HOP_BY_HOP_REQUEST_HEADERS);

      const requester = target.protocol === 'https:' ? httpsRequest : httpRequest;
      const upstream = requester(
        new URL(pathname + search, target),
        { method: req.method, headers, timeout: 125_000 },
        (response) => {
          const outgoing = { ...response.headers };
          stripHopByHop(outgoing, HOP_BY_HOP_RESPONSE_HEADERS);
          const streaming = /^text\/event-stream(?:;|$)/i.test(outgoing['content-type'] ?? '');
          if (streaming) {
            outgoing['x-accel-buffering'] = 'no';
            outgoing['cache-control'] = 'private, no-store, no-transform';
          }
          res.writeHead(response.statusCode ?? 502, outgoing);
          if (streaming) res.flushHeaders();
          response.pipe(res);
        }
      );

      upstream.on('timeout', () => upstream.destroy(new Error('timeout')));
      upstream.on('error', () => {
        if (!res.headersSent) {
          res.writeHead(502, { 'Content-Type': 'application/json' });
          res.end(
            JSON.stringify({
              code: 'CHANNEL_UPSTREAM_UNAVAILABLE',
              message: serviceUnavailable,
            })
          );
        } else {
          res.destroy();
        }
      });
      res.on('close', () => {
        if (!res.writableFinished) upstream.destroy();
      });
      req.pipe(upstream);
      return;
    }

    if (!['GET', 'HEAD'].includes(req.method)) {
      res.writeHead(405);
      res.end();
      return;
    }

    const isEntry =
      pathname === '/' ||
      /^\/(?:e|preview)\/[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\/?$/.test(pathname);
    if (!isEntry && !/^\/assets\/[A-Za-z0-9_.-]+$/.test(pathname)) {
      res.writeHead(404);
      res.end();
      return;
    }

    const file = await realpath(
      join(dist, isEntry ? 'index.html' : pathname.slice(1))
    );
    if (!file.startsWith(dist + sep)) {
      res.writeHead(404);
      res.end();
      return;
    }

    const content = await readFile(file);
    res.setHeader(
      'Content-Type',
      MIME_TYPES[extname(file)] ?? 'application/octet-stream'
    );
    res.setHeader('Content-Length', content.length);
    res.setHeader(
      'Cache-Control',
      isEntry || file.endsWith('.txt') ? 'no-store' : 'public, max-age=31536000, immutable'
    );
    res.end(req.method === 'HEAD' ? undefined : content);
  } catch {
    if (!res.headersSent) res.writeHead(404);
    res.end();
  }
}

server.listen(
  Number(process.env.STUDIO_MOBILE_PORT ?? 5181),
  process.env.STUDIO_MOBILE_HOST ?? '127.0.0.1',
  () => console.log(`studio-mobile listening on ${server.address().port}`)
);

for (const signal of ['SIGTERM', 'SIGINT']) {
  process.once(signal, () => server.close());
}
