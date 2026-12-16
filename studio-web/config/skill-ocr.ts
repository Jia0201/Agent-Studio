import {readFileSync} from 'node:fs';
import {dirname, join} from 'node:path';
import {createRequire} from 'node:module';
import type {Plugin} from 'vite';

const resolve = createRequire(import.meta.url).resolve;
const prefix = 'assets/skill-ocr-v1/';
const files = new Map([
  ['worker.min.js', 'tesseract.js/dist/worker.min.js'],
  ['worker.min.js.LICENSE.txt', 'tesseract.js/dist/worker.min.js.LICENSE.txt'],
  ['tesseract-core-lstm.wasm.js', 'tesseract.js-core/tesseract-core-lstm.wasm.js'],
  ['chi_sim.traineddata.gz', '@tesseract.js-data/chi_sim/4.0.0_best_int/chi_sim.traineddata.gz'],
  ['eng.traineddata.gz', '@tesseract.js-data/eng/4.0.0_best_int/eng.traineddata.gz'],
  ['Apache-2.0.txt', 'tesseract.js-core/LICENSE'],
  ['zip-js-license.txt', join(dirname(resolve('@zip.js/zip.js')), 'LICENSE')],
]);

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
        res.end(readFileSync(resolve(source)));
      });
    },
    generateBundle() {
      for (const [name, source] of files) {
        this.emitFile({type:'asset', fileName:prefix + name, source:readFileSync(resolve(source))});
      }
    },
  };
}
