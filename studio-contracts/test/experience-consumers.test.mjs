import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import Ajv2020 from 'ajv/dist/2020.js';
const fixtures=JSON.parse(readFileSync(new URL('../fixtures/experience-consumers.json',import.meta.url)));
const validators=new Map();
for(const sample of fixtures.cases){if(!validators.has(sample.schema))validators.set(sample.schema,new Ajv2020({strict:false}).compile(JSON.parse(readFileSync(new URL(`../schemas/experience-consumer-${sample.schema}.schema.json`,import.meta.url)))));test('Experience consumer shared contract: '+sample.name,()=>assert.equal(validators.get(sample.schema)(sample.input),sample.valid));}
