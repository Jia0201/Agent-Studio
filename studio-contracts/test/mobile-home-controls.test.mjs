import assert from 'node:assert/strict';
import {spawnSync} from 'node:child_process';
import {readFileSync} from 'node:fs';
import test from 'node:test';
import Ajv from 'ajv/dist/2020.js';

const read = path => JSON.parse(readFileSync(new URL('../' + path, import.meta.url)));
const ajv = new Ajv({strict:false, validateFormats:false});
const home = ajv.compile(read('schemas/legacy-mobile-home.schema.json'));
const experience = ajv.compile(read('schemas/experience-detail.schema.json'));
const {publishedDetail} = read('fixtures/experience-responses.json');
const controls = read('fixtures/mobile-home-controls.json');

test('attachment visibility respects explicit settings and preserves older home snapshots', () => {
  const source = new URL('../typescript/h5-control.ts', import.meta.url).href;
  const script = `import {attachmentsVisible} from ${JSON.stringify(source)};
    console.log(JSON.stringify(${JSON.stringify(controls.valid)}.map(attachmentsVisible)));`;
  const result = spawnSync(process.execPath, ['--experimental-strip-types', '--input-type=module', '-e', script],
    {encoding:'utf8', timeout:10000});
  assert.equal(result.status, 0, result.stderr);
  assert.deepEqual(JSON.parse(result.stdout), [true, false, true]);
});

function checkHomeFields(fixtures, fields) {
  for (const [group, examples] of Object.entries(fixtures)) {
    for (const example of examples) {
      const detail = structuredClone(publishedDetail);
      const {document} = detail.publication.presentation;
      for (const field of fields) delete document[field];
      Object.assign(document, example);
      assert.equal(home(document), group === 'valid', ajv.errorsText(home.errors));
      assert.equal(experience(detail), group === 'valid', ajv.errorsText(experience.errors));
    }
  }
}

test('home and published experience validate the same versioned attachment switch', () => {
  checkHomeFields(controls, ['inputsVersion', 'showAttachments', 'showVoice']);
});

test('home and published experience only accept a UUID for a custom icon or omission for the default', () => {
  checkHomeFields(read('fixtures/mobile-home-icons.json'), ['iconAssetId']);
});
