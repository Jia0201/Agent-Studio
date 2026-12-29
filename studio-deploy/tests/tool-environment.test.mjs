import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';

const source = relative => readFileSync(new URL('../../' + relative, import.meta.url), 'utf8');
const packages = JSON.parse(source('studio-web/src/features/resources/tools/runtimePackages.json'));
const docker = source('studio-sandbox/Dockerfile.program');
const python = source('studio-sandbox/guest-launcher/requirements.txt');
const java = source('studio-sandbox/guest-launcher/pom.xml');
const javaLock = source('studio-sandbox/guest-launcher/java-libraries.sha256');

const node = JSON.parse(source('studio-sandbox/guest-launcher/package.json'));
const nodeLock = JSON.parse(source('studio-sandbox/guest-launcher/package-lock.json'));
const pythonLock = source('studio-sandbox/guest-launcher/requirements.lock');

function normalized(entries) {
  return entries.map(([name, version]) => name.toLowerCase() + '@' + version).sort();
}

test('工具环境中直接支持的库与镜像构建声明保持一致', () => {
  const managed = java.match(/<dependencyManagement>[^]*?<\/dependencyManagement>/)?.[0] ?? '';
  const javaPackages = xml => [...xml.matchAll(/<dependency>[^]*?<artifactId>([^<]+)<\/artifactId>\s*<version>([^<]+)<\/version>/g)]
    .map(([,name,version]) => [name,version]);
  for (const [name, version] of javaPackages(managed)) {
    assert.ok(packages.java.transitive.some(pkg => pkg.name === name && pkg.version === version), name);
  }
  const expected = {
    python: python.split(/\r?\n/).map(row => row.trim()).filter(row => row && !row.startsWith('#')).map(row => row.split('==')),
    java: javaPackages(java.replace(managed, '')),
    node: Object.entries(node.dependencies),
  };
  for (const [kind, direct] of Object.entries(expected)) {
    assert.ok(direct.length,kind);
    const installed = packages[kind];
    assert.deepEqual(normalized(installed.direct.map(pkg => [pkg.name,pkg.version])), normalized(direct),kind);
    const keys = [...installed.direct,...installed.transitive].map(pkg => pkg.name + '@' + pkg.version);
    assert.equal(new Set(keys).size, keys.length);
  }
  assert.ok(docker.includes('python:' + packages.python.version + '-'));
  assert.ok(docker.includes('node:' + packages.node.version + '-'));
  assert.ok(docker.includes('temurin-' + packages.java.version.split('.')[0]));
});

test('工作台中的传递依赖与脚本镜像锁一致', () => {
  const runtimeJars = javaLock.trim().split(/\r?\n/).map(line => line.split('  ')[1]).filter(path => path.endsWith('.jar'));
  const javaPackages = [...packages.java.direct, ...packages.java.transitive];
  assert.deepEqual(new Set(javaPackages.map(pkg => pkg.name + '-' + pkg.version + '.jar')), new Set(runtimeJars), 'java');
  const nodePackages = Object.entries(nodeLock.packages)
    .filter(([path]) => path).map(([path, info]) => [path.split('node_modules/').at(-1), info.version]);
  const pythonPackages = [...pythonLock.matchAll(/^([\w.-]+)==(\S+)/gm)].map(([,name,version]) => [name,version]);
  for (const [kind, locked] of Object.entries({python: pythonPackages, node: nodePackages})) {
    const listed = [...packages[kind].direct,...packages[kind].transitive];
    const keys = rows => normalized(rows).map(key => kind === 'python' ? key.replace(/[-_.]+(?=[^@]+@)/g,'-') : key);
    assert.deepEqual(new Set(keys(listed.map(pkg => [pkg.name,pkg.version]))), new Set(keys(locked)), kind);
  }
});
