'use strict';

// Prepare a relocatable, offline OCR runtime from the existing web lockfile.
// No dependency on an existing studio-web/node_modules or a YAML package.
const fs = require('node:fs');
const path = require('node:path');
const { createRequire } = require('node:module');
const { spawnSync } = require('node:child_process');

const web = path.resolve(__dirname, '../../studio-web');
const cli = path.resolve(__dirname, '../src/main/resources/asset-ocr/recognize.cjs');
const names = ['tesseract.js', 'tesseract.js-core', '@tesseract.js-data/chi_sim', '@tesseract.js-data/eng'];
const file = name => fs.readFileSync(name, 'utf8');
const manifest = name => JSON.parse(file(name));
function requireOk(ok, reason) {
  if (!ok) throw new Error(reason);
}

function prepare(destination, store) {
  const pkg = manifest(path.join(web, 'package.json'));
  const lock = file(path.join(web, 'pnpm-lock.yaml'));
  const start = lock.indexOf('\nimporters:\n');
  const end = lock.indexOf('\npackages:\n');
  requireOk(lock.startsWith("lockfileVersion: '9.0'") && start > 0 && end > start, '不支持此锁文件格式');
  // Select exact entries from the single web importer. Preserve all integrity
  // hashes and transitive snapshots unchanged for pnpm's frozen resolution.
  const entries = names.map(name => {
    const version = pkg.dependencies[name];
    const entry = '      ' + (name.startsWith('@') ? "'" + name + "'" : name)
      + ':\n        specifier: ' + version + '\n        version: ' + version + '\n';
    requireOk(/^\d+\.\d+\.\d+$/.test(version) && lock.slice(start, end).includes('\n' + entry),
      'Web 清单和锁文件版本不一致：' + name);
    return entry;
  });
  fs.mkdirSync(destination, { recursive: true });
  requireOk(fs.readdirSync(destination).length === 0, '目标必须是空目录');
  const stage = fs.mkdtempSync(path.join(destination, '.prepare-'));
  try {
    const dependencies = Object.fromEntries(names.map(name => [name, pkg.dependencies[name]]));
    fs.writeFileSync(path.join(stage, 'package.json'), JSON.stringify({
      private: true, packageManager: pkg.packageManager, dependencies,
    }));
    fs.writeFileSync(path.join(stage, 'pnpm-lock.yaml'), lock.slice(0, start)
      + '\nimporters:\n\n  .:\n    dependencies:\n' + entries.join('') + lock.slice(end));
    const run = args => spawnSync('pnpm', args, {
      cwd: stage, timeout: 120_000, encoding: 'utf8',
      env: { PATH: process.env.PATH, HOME: process.env.HOME, CI: 'true',
        COREPACK_ENABLE_NETWORK: '0', COREPACK_ENABLE_DOWNLOAD_PROMPT: '0',
        npm_config_offline: 'true', npm_config_manage_package_manager_versions: 'false' },
    });
    const version = run(['--version']);
    requireOk(version.status === 0 && 'pnpm@' + version.stdout.trim() === pkg.packageManager,
      '请预装 ' + pkg.packageManager + '，离线环境不能自动下载');
    const install = run(['install', '--offline', '--frozen-lockfile', '--ignore-scripts',
      '--ignore-workspace', '--ignore-pnpmfile', '--prod', '--config.node-linker=hoisted',
      '--package-import-method=copy', '--config.verify-store-integrity=true',
      ...(store ? ['--store-dir=' + store] : [])]);
    const code = install.error?.code || (install.stdout + install.stderr)
      .match(/\b(ERR_PNPM_[A-Z_]+|EACCES|EPERM|ENOENT|EINTEGRITY)\b/)?.[0] || install.status;
    requireOk(install.status === 0, '冻结安装失败 ' + code + '，请检查离线 pnpm store 是否完整且可访问');
    const modules = path.join(stage, 'node_modules');
    // Hoisted packages resolve directly. Never ship builder paths or pnpm state.
    for (const metadata of ['.bin', '.pnpm', '.modules.yaml', '.pnpm-workspace-state-v1.json']) {
      fs.rmSync(path.join(modules, metadata), { recursive: true, force: true });
    }
    check(modules);
    fs.renameSync(modules, path.join(destination, 'node_modules'));
  } finally {
    fs.rmSync(stage, { recursive: true, force: true });
  }
}

function check(modules) {
  requireOk(fs.existsSync(modules), '找不到 node_modules');
  const root = fs.realpathSync(modules);
  const checked = new Set();
  function inspect(name, parent) {
    const candidates = parent ? createRequire(parent).resolve.paths(name) : [root];
    const entry = candidates.map(dir => path.join(dir, name, 'package.json'))
      .find(item => item.startsWith(root + path.sep) && fs.existsSync(item));
    requireOk(entry, '缺少本地依赖 ' + name);
    const resolved = fs.realpathSync(entry);
    requireOk(resolved.startsWith(root + path.sep), '依赖指向运行目录外 ' + name);
    if (checked.has(resolved)) return;
    checked.add(resolved);
    const pkg = manifest(resolved);
    requireOk(pkg.name === name, '包名不匹配 ' + name);
    for (const dep of Object.keys(pkg.dependencies || {})) inspect(dep, resolved);
  }
  for (const name of names) inspect(name);
  // A generated white 64x64 PNG exercises the same checksum, Worker and WASM
  // path as AssetOcr.java. The diagnostic never accepts a user's image.
  const png = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAEAAAABACAAAAACPAi4CAAAAKUlEQVR4nO3MQREAAAwCIPuX1hD77SAA6VEEAoFAIBAIBAKBQCAQfA8Gpwvw4pr3blgAAAAASUVORK5CYII=', 'base64');
  const result = spawnSync(process.execPath,
    ['--max-old-space-size=256', '-e', file(cli), 'asset-ocr', root],
    { input: png, env: {}, timeout: 65_000, maxBuffer: 4096 });
  requireOk(result.status === 0 && result.stdout.length === 0 && result.stderr.length === 0,
    'OCR 自检失败，请检查 Tesseract 版本、WASM、简体中文和英文语言包');
  console.log('OCR OK  Node ' + process.version + '  packages=' + checked.size + '  chi_sim+eng');
}

try {
  const [command, destination, store] = process.argv.slice(2);
  requireOk(['prepare', 'check'].includes(command) && destination && path.isAbsolute(destination)
    && process.argv.length <= 5 && (!store || (command === 'prepare' && path.isAbsolute(store))),
    '用法：node asset-ocr-runtime.cjs prepare|check 绝对目录 [离线 store 绝对路径]');
  const [major, minor] = process.versions.node.split('.').map(Number);
  requireOk(major > 22 || (major === 22 && minor >= 12), '需要 Node.js >=22.12');
  const modules = path.join(destination, 'node_modules');
  if (command === 'prepare') prepare(destination, store);
  else check(modules);
  console.log('STUDIO_ASSET_OCR_NODE=' + process.execPath);
  console.log('STUDIO_ASSET_OCR_MODULES=' + modules);
} catch (error) {
  console.error(error.code || error.message);
  process.exitCode = 1;
}
