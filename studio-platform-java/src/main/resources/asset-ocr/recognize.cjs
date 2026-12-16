'use strict';

// One validated PNG in, one UTF-8 result out. Never print worker diagnostics or input.
const { createHash } = require('node:crypto');
const { readFileSync } = require('node:fs');
const { createRequire } = require('node:module');
const { isAbsolute, join } = require('node:path');
const { Worker } = require('node:worker_threads');

const maxBytes = 32 * 1024 * 1024;
const maxEdge = 2400;
// @tesseract.js-data 1.0.0, 4.0.0_best_int. Reject partial installs instead of
// Tesseract silently continuing with only one language.
const languages = {
  chi_sim: 'b8a23f10c7de500891eb458a8adc9cc58ab7f242f08b7d149f5e9aea4ad5db7c',
  eng: '45b4cb346724ac1774f1c36f42f182b887bcdb28ebe63e6fff90ac41f3fcff91',
};

async function readImage() {
  const chunks = [];
  let size = 0;
  for await (const chunk of process.stdin) {
    size += chunk.length;
    if (size > maxBytes) throw new Error();
    chunks.push(chunk);
  }
  const png = Buffer.concat(chunks, size);
  if (size < 45 || png.toString('hex', 0, 16) !== '89504e470d0a1a0a0000000d49484452'
      || png.toString('hex', size - 12) !== '0000000049454e44ae426082') throw new Error();
  const width = png.readUInt32BE(16);
  const height = png.readUInt32BE(20);
  if (!width || !height || width > maxEdge || height > maxEdge) throw new Error();
  return png;
}

async function recognize(modules, image) {
  const langs = Object.entries(languages).map(([code, hash]) => {
    const data = readFileSync(join(modules, '@tesseract.js-data', code,
      '4.0.0_best_int', code + '.traineddata.gz'));
    if (createHash('sha256').update(data).digest('hex') !== hash) throw new Error();
    return { code, data };
  });

  const manifest = join(modules, 'tesseract.js/package.json');
  if (JSON.parse(readFileSync(manifest, 'utf8')).version !== '6.0.1'
      || createRequire(manifest)('tesseract.js-core/package.json').version !== '6.0.0') throw new Error();
  // Use the pinned tesseract.js 6.0.1 worker protocol. Loading byte arrays and
  // initializing by language name separately bypasses the URL/cache loader.
  const jobs = [
    ['load', { options: { lstmOnly: true } }],
    ['loadLanguage', { langs, options: { cacheMethod: 'none', lstmOnly: true } }],
    ['initialize', { langs: Object.keys(languages).join('+'), oem: 1 }],
    ['recognize', { image, options: {}, output: { text: true } }],
  ];
  const worker = new Worker(join(modules, 'tesseract.js/src/worker-script/node/index.js'),
    { stdout: true, stderr: true });
  worker.stdout.resume();
  worker.stderr.resume();
  try {
    return await new Promise((resolve, reject) => {
      let index = 0;
      function send() {
        const [action, payload] = jobs[index];
        worker.postMessage({ workerId: 'ocr', jobId: action, action, payload });
      }
      worker.once('error', reject);
      worker.once('messageerror', reject);
      worker.once('exit', reject);
      worker.on('message', ({ action, status, data }) => {
        if (status === 'progress') return;
        if (status !== 'resolve' || action !== jobs[index][0]) return reject();
        if (action === 'recognize') {
          if (typeof data?.text !== 'string') return reject();
          return resolve(data.text.trim());
        }
        index++;
        send();
      });
      send();
    });
  } finally {
    await worker.terminate();
  }
}

async function main() {
  const modules = process.argv[2];
  if (process.argv.length !== 3 || !isAbsolute(modules)) throw new Error();
  const text = await recognize(modules, await readImage());
  process.stdout.write(text, error => process.exit(error ? 1 : 0));
}

const fail = () => process.exit(1);
process.on('uncaughtException', fail);
process.stdout.on('error', fail);
setTimeout(fail, 60_000);
main().catch(fail);
