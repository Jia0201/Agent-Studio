import {createHash} from 'node:crypto';
import {readFileSync} from 'node:fs';
import {dirname, join} from 'node:path';
import {createRequire} from 'node:module';
import type {Plugin} from 'vite';

const resolve = createRequire(import.meta.url).resolve;
const prefix = 'assets/skill-ocr-v1/';
// SHA-256 over the original .gz files. Recheck the upstream license on any data update.
const tessdata = 'https://github.com/naptha/tessdata/tree/806cd9adc8c6e8abc11c782db1818c990576bebc/4.0.0_best_int';
const modelHashes = new Map([
  ['chi_sim.traineddata.gz', 'b8a23f10c7de500891eb458a8adc9cc58ab7f242f08b7d149f5e9aea4ad5db7c'],
  ['eng.traineddata.gz', '45b4cb346724ac1774f1c36f42f182b887bcdb28ebe63e6fff90ac41f3fcff91'],
]);
const files = new Map([
  ['worker.min.js', 'tesseract.js/dist/worker.min.js'],
  ['worker.min.js.LICENSE.txt', 'tesseract.js/dist/worker.min.js.LICENSE.txt'],
  ['tesseract-core-lstm.wasm.js', 'tesseract.js-core/tesseract-core-lstm.wasm.js'],
  ['chi_sim.traineddata.gz', '@tesseract.js-data/chi_sim/4.0.0_best_int/chi_sim.traineddata.gz'],
  ['eng.traineddata.gz', '@tesseract.js-data/eng/4.0.0_best_int/eng.traineddata.gz'],
  ['Apache-2.0.txt', 'tesseract.js-core/LICENSE'],
  ['tessdata-LICENSE.txt', './tessdata-LICENSE.txt'],
  ['zip-js-license.txt', join(dirname(resolve('@zip.js/zip.js')), 'LICENSE')],
]);

function asset(name: string, source: string) {
  const bytes = readFileSync(resolve(source));
  if (name.endsWith('.traineddata.gz') && createHash('sha256').update(bytes).digest('hex') !== modelHashes.get(name)) {
    throw new Error(`Unreviewed Tesseract model: ${name}`);
  }
  if (name === 'tessdata-LICENSE.txt') {
    return `Tesseract models: ${[...modelHashes.keys()].join(', ')}\n${tessdata}\n\n${bytes.toString('utf8')}`;
  }
  return bytes;
}

// Tesseract requests language files by exact name. Only serve this fixed list, never a CDN.
export function skillOcrAssets(): Plugin {
  return {
    name: 'skill-ocr-assets',
    configureServer(server) {
      server.middlewares.use('/' + prefix, (req, res, next) => {
        const name = (req.url ?? '').slice(1);
        const source = files.get(name);
        if (!source) return next();
        res.setHeader('Content-Type', name.endsWith('.js') ? 'text/javascript' :
          name.endsWith('.gz') ? 'application/gzip' : 'text/plain');
        res.end(asset(name, source));
      });
    },
    generateBundle() {
      for (const [name, source] of files) {
        this.emitFile({type:'asset', fileName:prefix + name, source:asset(name, source)});
      }
    },
  };
}
