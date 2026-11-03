import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import Ajv2020 from 'ajv/dist/2020.js';
const cases=JSON.parse(readFileSync(new URL('../fixtures/legacy-resource-inputs.json',import.meta.url)));
for(const sample of cases)test('shared Java/web resource contract: '+sample.name,()=>{
 const ajv=new Ajv2020({strict:false});
 ajv.addFormat('uuid',/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i);
 ajv.addFormat('uri',value=>{try{return Boolean(new URL(value).protocol);}catch{return false;}});
 const schema=JSON.parse(readFileSync(new URL(`../schemas/legacy-${sample.schema}.schema.json`,import.meta.url)));
 assert.equal(ajv.compile(schema)(sample.input),sample.valid);
});
