import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';

const source = relative => readFileSync(new URL('../../' + relative, import.meta.url), 'utf8');
const packages = JSON.parse(source('studio-web/src/features/resources/tools/runtimePackages.json'));
const docker = source('studio-sandbox/Dockerfile.program');
const python = source('studio-sandbox/guest-launcher/requirements.txt');
const java = source('studio-sandbox/guest-launcher/pom.xml');

function normalized(entries) {
  return entries.map(([name, version]) => name.toLowerCase() + '@' + version).sort();
}

test('工具环境中直接支持的库与镜像构建声明保持一致', () => {
  const expected = {
    python: python.split(/\r?\n/).map(row => row.trim()).filter(row => row && !row.startsWith('#')).map(row => row.split('==')),
    java: [...java.matchAll(/<dependency>[^]*?<artifactId>([^<]+)<\/artifactId>\s*<version>([^<]+)<\/version>/g)]
      .map(([,name,version]) => [name,version]),
    node: [...docker.split('\n').filter(row => row.includes('npm install')).join(' ').matchAll(/\s([\w-]+)@([\d.]+)/g)]
      .map(([,name,version]) => [name,version]),
  };
  for (const [kind, direct] of Object.entries(expected)) {
    assert.ok(direct.length,kind);
    const installed = packages[kind];
    assert.deepEqual(normalized(installed.direct.map(pkg => [pkg.name,pkg.version])), normalized(direct),kind);
    const keys = [...installed.direct,...installed.transitive].map(pkg => pkg.name + '@' + pkg.version);
    assert.equal(new Set(keys).size, keys.length);
  }
  assert.ok(docker.includes('python:' + packages.python.version + '-'));
  assert.ok(docker.includes('node:' + packages.node.version.split('.')[0] + '-'));
  assert.ok(docker.includes('temurin-' + packages.java.version.split('.')[0]));
});
