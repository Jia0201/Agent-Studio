'use strict';

// node --test studio-platform-java/src/test/asset-ocr/recognize.test.cjs
// Requires the project's JDK (JAVA_HOME), a Chinese font and installed studio-web dependencies.
const { test, after } = require('node:test');
const assert = require('node:assert/strict');
const { execFileSync, spawnSync } = require('node:child_process');
const { mkdirSync, mkdtempSync, readFileSync, readdirSync, rmSync, symlinkSync, writeFileSync } = require('node:fs');
const { join, resolve } = require('node:path');

const project = resolve(__dirname, '../../../..');
const modules = join(project, 'studio-web/node_modules');
const cli = resolve(__dirname, '../../main/resources/asset-ocr/recognize.cjs');
const local = join(project, '.local');
mkdirSync(local, { recursive: true });
const work = mkdtempSync(join(local, 'assets-ocr-test-'));
after(() => rmSync(work, { recursive: true, force: true }));

// A preload is inherited by worker_threads too. Any attempt at network I/O must fail.
const offline = join(work, 'offline.cjs');
writeFileSync(offline, `
  const deny = () => process.exit(70);
  globalThis.fetch = deny;
  require('node:net').Socket.prototype.connect = deny;
  require('node:dgram').createSocket = deny;
`);
const fixture = join(work, 'Sample.java');
writeFileSync(fixture, `
  import java.awt.*;
  import java.awt.image.BufferedImage;
  import java.io.File;
  import javax.imageio.ImageIO;
  class Sample {
    public static void main(String[] args) throws Exception {
      var image = new BufferedImage(1000, 340, BufferedImage.TYPE_INT_RGB);
      var g = image.createGraphics();
      g.setColor(Color.WHITE);
      g.fillRect(0, 0, 1000, 340);
      ImageIO.write(image, "png", new File("blank.png"));
      g.setColor(Color.BLACK);
      g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
      g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 88));
      if (g.getFont().canDisplayUpTo("中文识别测试") != -1) throw new IllegalStateException("Chinese font required");
      g.drawString("中文识别测试", 80, 125);
      g.drawString("STUDIO 2026", 80, 260);
      g.dispose();
      ImageIO.write(image, "png", new File("sample.png"));
    }
  }
`);
const java = process.env.JAVA_HOME ? join(process.env.JAVA_HOME, 'bin/java') : 'java';
execFileSync(java, ['-Djava.awt.headless=true', '-Djava.io.tmpdir=' + work, '-Duser.home=' + work,
  '-Dfile.encoding=UTF-8', fixture], { cwd: work, timeout: 30_000 });
const image = readFileSync(join(work, 'sample.png'));

function run(input, expected, root = modules, asResource = false) {
  const files = readdirSync(work);
  const entry = asResource ? ['-e', readFileSync(cli, 'utf8'), 'asset-ocr'] : [cli];
  const result = spawnSync(process.execPath, ['--max-old-space-size=256', '--require', offline, ...entry, root], {
    cwd: work, input, timeout: 30_000, encoding: 'utf8',
    env: { HOME: work, TMPDIR: work },
  });
  assert.ifError(result.error);
  assert.equal(result.signal, null);
  assert.equal(result.status, expected);
  assert.equal(result.stderr, '');
  assert.deepEqual(readdirSync(work), files, 'must not cache OCR data');
  if (expected !== 0) assert.equal(result.stdout, '');
  return result.stdout;
}

test('offline Chinese and English recognition returns only the extracted text', () => {
  assert.equal(run(image, 0, modules, true).replace(/\s/g, ''), '中文识别测试STUDIO2026');
});

test('a blank PNG succeeds with no text', () => {
  assert.equal(run(readFileSync(join(work, 'blank.png')), 0), '');
});

test('invalid, truncated and out-of-bounds images fail silently', () => {
  run(Buffer.alloc(0), 1);
  run(Buffer.from('not a PNG'), 1);
  run(image.subarray(0, -12), 1);
  const oversized = Buffer.from(image);
  oversized.writeUInt32BE(2401, 16);
  run(oversized, 1);
  run(Buffer.alloc(32 * 1024 * 1024 + 1), 1);
});

test('missing dependency or trained data and relative module paths fail closed', () => {
  const noWorker = join(work, 'no-worker');
  mkdirSync(noWorker);
  symlinkSync(join(modules, '@tesseract.js-data'), join(noWorker, '@tesseract.js-data'), 'dir');
  run(image, 1, noWorker);
  mkdirSync(join(noWorker, 'tesseract.js'));
  writeFileSync(join(noWorker, 'tesseract.js/package.json'), '{"version":"0.1.0"}');
  run(image, 1, noWorker);
  const noEnglish = join(work, 'no-english');
  mkdirSync(join(noEnglish, '@tesseract.js-data'), { recursive: true });
  symlinkSync(join(modules, 'tesseract.js'), join(noEnglish, 'tesseract.js'), 'dir');
  symlinkSync(join(modules, '@tesseract.js-data/chi_sim'), join(noEnglish, '@tesseract.js-data/chi_sim'), 'dir');
  run(image, 1, noEnglish);
  const corrupt = join(noEnglish, '@tesseract.js-data/eng/4.0.0_best_int');
  mkdirSync(corrupt, { recursive: true });
  writeFileSync(join(corrupt, 'eng.traineddata.gz'), 'invalid');
  run(image, 1, noEnglish);
  run(image, 1, 'node_modules');
});
