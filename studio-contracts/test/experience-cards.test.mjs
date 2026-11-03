import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {fileURLToPath} from 'node:url';
import {spawnSync} from 'node:child_process';
test('experience cards real TypeScript parser matches shared Java fixtures including zero, false and invalid envelopes',()=>{
 const fixture=JSON.parse(readFileSync(new URL('../fixtures/experience-cards.json',import.meta.url)));
 const child=spawnSync(process.execPath,['--experimental-strip-types',fileURLToPath(new URL('./helpers/experience-cards-zod.mjs',import.meta.url))],{encoding:'utf8',timeout:15000});
 assert.equal(child.status,0,child.stderr);
 assert.deepEqual(JSON.parse(child.stdout),fixture.map(sample=>({name:sample.name,actual:sample.expected})));
});
