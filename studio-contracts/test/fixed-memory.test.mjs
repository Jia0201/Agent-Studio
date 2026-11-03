import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import Ajv2020 from 'ajv/dist/2020.js';
const load=path=>JSON.parse(readFileSync(new URL(`../${path}`,import.meta.url)));
const validators=Object.fromEntries(['memory-snapshot.v1','fixed-memory.v1'].map(name=>[name,new Ajv2020({strict:true}).compile(load(`schemas/${name}.schema.json`))]));
for(const sample of load('fixtures/fixed-memory.json'))test(`fixed memory: ${sample.name}`,()=>assert.equal(validators[sample.schema](sample.input),sample.valid));
