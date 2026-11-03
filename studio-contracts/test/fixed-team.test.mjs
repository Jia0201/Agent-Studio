import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import Ajv2020 from 'ajv/dist/2020.js';
const fixture=JSON.parse(readFileSync(new URL('../fixtures/fixed-team.json',import.meta.url)));
const validate=new Ajv2020({strict:true}).compile(JSON.parse(readFileSync(new URL('../schemas/fixed-team.v1.schema.json',import.meta.url))));
for(const sample of fixture.cases)test(`fixed-team: ${sample.name}`,()=>assert.equal(validate({...fixture.base,...sample.patch}),sample.valid,JSON.stringify(validate.errors)));
