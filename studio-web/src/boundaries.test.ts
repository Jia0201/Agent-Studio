import { test } from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, readFileSync, readdirSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { resolve, dirname, relative } from 'node:path';
import { createDevProxy, isDevOriginAllowed, isLocalArtifact, resolveDevBridge } from '../config/vite-dev-bridge.ts';

const root = resolve(import.meta.dirname, '..');

test('fresh workbench proxies local services, with development-only overrides', (t) => {
  const dir = mkdtempSync(resolve(tmpdir(), 'studio web-'));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  for (const key of ['STUDIO_COMPAT_API_URL', 'STUDIO_AGENT_RUNTIME_URL', 'VITE_STUDIO_H5_URL',
    'STUDIO_ENABLE_CONTROLLED_ENTRY', 'STUDIO_LOCAL_IDENTITY_FILE']) {
    const saved = process.env[key];
    delete process.env[key];
    t.after(() => {
      if (saved === undefined) delete process.env[key];
      else process.env[key] = saved;
    });
  }

  const read = () => resolveDevBridge('serve', 'development', dir);
  const initial = read();
  const defaults = createDevProxy(initial);
  for (const path of ['/api', '/agent/chat_stream', '/v2']) {
    assert.equal(defaults[path].target, 'http://127.0.0.1:18100');
  }
  assert.equal(defaults['/agent-runtime'].target, 'http://127.0.0.1:18108');
  assert.equal(initial.h5Url, 'http://127.0.0.1:5181/');
  assert.equal(initial.identity, null);
  writeFileSync(resolve(dir, '.env.development'), [
    'STUDIO_COMPAT_API_URL=http://127.0.0.1:19000',
    'STUDIO_AGENT_RUNTIME_URL=http://127.0.0.1:19008',
    'VITE_STUDIO_H5_URL=http://127.0.0.1:19001/',
    'STUDIO_ENABLE_CONTROLLED_ENTRY=true',
    'STUDIO_LOCAL_IDENTITY_FILE=must-not-be-read',
  ].join('\n'));
  writeFileSync(resolve(dir, '.env.development.local'), 'STUDIO_COMPAT_API_URL=http://127.0.0.1:19002/');
  const custom = read();
  assert.equal(custom.identity, null);
  assert.equal(custom.h5Url, 'http://127.0.0.1:19001/');
  const proxy = createDevProxy(custom);
  assert.equal(proxy['/v2'].target, 'http://127.0.0.1:19002');
  assert.equal(proxy['/api'].target, proxy['/v2'].target);
  assert.equal(proxy['/agent-runtime'].target, 'http://127.0.0.1:19008');
  assert.equal(resolveDevBridge('build', 'development', dir).h5Url, '');
  process.env.STUDIO_COMPAT_API_URL = '';
  assert.equal(createDevProxy(read())['/api'], undefined);
  for (const bad of ['https://example.invalid', 'http://127.0.0.1/path', 'http://u@127.0.0.1', 'http://127.0.0.1/?k=1']) {
    process.env.STUDIO_COMPAT_API_URL = bad;
    assert.throws(read, /STUDIO_COMPAT_API_URL/);
  }
  delete process.env.STUDIO_COMPAT_API_URL;
  process.env.STUDIO_AGENT_RUNTIME_URL = 'http://localhost:18108';
  assert.throws(read, /STUDIO_AGENT_RUNTIME_URL/);
  delete process.env.STUDIO_AGENT_RUNTIME_URL;
  process.env.VITE_STUDIO_H5_URL = 'http://127.0.0.1:5181/?ticket=bad';
  assert.throws(read, /VITE_STUDIO_H5_URL/);
  process.env.VITE_STUDIO_H5_URL = 'https://h5.example.org/chat/';
  assert.throws(read, /VITE_STUDIO_H5_URL/);
});

test('same-origin guard follows the actual Vite listening port, never request headers', () => {
  const origin = 'http://127.0.0.1:5200';
  assert.ok(isDevOriginAllowed({ origin: 'http://127.0.0.1:5180' }, 5180));
  assert.ok(isDevOriginAllowed({ origin }, 5200));
  assert.ok(isDevOriginAllowed({}, 5200));
  assert.ok(!isDevOriginAllowed({ origin }, undefined));
  assert.ok(!isDevOriginAllowed({ origin, 'sec-fetch-site': 'cross-site' }, 5200));
  assert.ok(!isDevOriginAllowed({ origin, host: '127.0.0.1:5200', 'x-forwarded-port': '5200' }, 5180));
  assert.ok(!isDevOriginAllowed({ origin: 'http://localhost:5200', host: 'localhost:5200' }, 5200));
  assert.ok(!isDevOriginAllowed({ origin: 'http://127.0.0.1:5180' }, 5200));
});

test('local artifacts stay outside the dev server and public build inputs', () => {
  for (const url of [
    '/output', '/output/example/index.html', '/output/example/script.ts?import',
    '/.local/settings.json', '/@fs/example/studio-web/output/report.json',
    '/@fs/example/studio-web/.local/config', '/%6futput/example', '/OUTPUT/TEST',
  ]) {
    assert.ok(isLocalArtifact(url), url);
  }
  for (const url of ['/', '/prompts', '/src/main.tsx', '/api/jobs/output', '/api/search?q=/output/']) {
    assert.equal(isLocalArtifact(url), false, url);
  }
  for (const entry of readdirSync(resolve(root, 'public'), { recursive: true, encoding: 'utf8' })) {
    assert.doesNotMatch(entry, /(?:^|[\\/])(?:output|\.local)(?:[\\/]|$)/i);
  }
});

function collectSources(directory: string): string[] {
  return readdirSync(directory, { withFileTypes: true }).flatMap((entry) =>
    entry.isDirectory()
      ? collectSources(resolve(directory, entry.name))
      : /\.(?:ts|tsx)$/.test(entry.name)
        ? [resolve(directory, entry.name)]
        : []
  );
}

test('frontend relative imports stay inside its own independently built project', () => {
  for (const file of collectSources(resolve(root, 'src'))) {
    const content = readFileSync(file, 'utf8');
    for (const match of content.matchAll(
      /(?:from\s*|import\s*\()(['"])([^'"]+)\1/g
    )) {
      const specifier = match[2];
      if (!specifier.startsWith('.')) continue;
      const target = relative(root, resolve(dirname(file), specifier));
      assert.ok(
        !target.startsWith('..'),
        `${relative(root, file)} imports external business source ${specifier}`
      );
    }
  }
});

test('shared layer does not depend on feature modules', () => {
  const sharedDir = resolve(root, 'src/shared');
  for (const file of collectSources(sharedDir)) {
    const content = readFileSync(file, 'utf8');
    assert.doesNotMatch(
      content,
      /from\s*['"]@\/features\//,
      `${relative(root, file)} in src/shared must not import from @/features`
    );
  }
});

test('routing uses History API paths via react-router without hash URLs', () => {
  for (const file of collectSources(resolve(root, 'src'))) {
    if (file.endsWith('boundaries.test.ts')) continue;
    const content = readFileSync(file, 'utf8');
    assert.doesNotMatch(
      content,
      /['"`]#(?:\/|P\d+|agent\b)/,
      `${relative(root, file)} still contains a hash URL`
    );
    assert.doesNotMatch(
      content,
      /\blocation\.hash\b|\bhashchange\b/,
      `${relative(root, file)} still references location.hash or hashchange`
    );
  }
});

test('full workbench remains the default; Java validation has a separate document', () => {
  assert.match(
    readFileSync(resolve(root, 'index.html'), 'utf8'),
    /src="\/src\/entries\/workbench\/main\.tsx"/
  );
  assert.match(
    readFileSync(resolve(root, 'java.html'), 'utf8'),
    /src="\/src\/entries\/java\/main\.tsx"/
  );
});
