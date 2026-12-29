import { createHash } from 'node:crypto';
import { createServer } from 'vite';
import { expect, it } from 'vitest';

it('allows the Vite React preamble without allowing arbitrary inline scripts', async () => {
  const server = await createServer({
    mode: 'development',
    logLevel: 'error',
    server: { host: '127.0.0.1', port: 0, open: false },
  });
  try {
    await server.listen();
    const address = server.httpServer?.address();
    if (!address || typeof address === 'string') throw new Error('Missing development server port');
    const page = await fetch(`http://127.0.0.1:${address.port}/`);
    expect(page.status).toBe(200);
    const scripts = Array.from((await page.text()).matchAll(/<script[^>]*>([\s\S]*?)<\/script>/g),
      match => match[1]).filter(Boolean);
    expect(scripts).toHaveLength(1);
    expect(scripts[0]).toContain('/@react-refresh');
    const digest = createHash('sha256').update(scripts[0]).digest('base64');
    const policy = page.headers.get('content-security-policy');
    expect(policy?.split(';').map(part => part.trim())).toContain(`script-src 'self' 'sha256-${digest}'`);
  } finally {
    await server.close();
  }
}, 20_000);
