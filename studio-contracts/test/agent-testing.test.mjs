import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {fileURLToPath} from 'node:url';
import {spawnSync} from 'node:child_process';
import Ajv2020 from 'ajv/dist/2020.js';
const fixture=JSON.parse(readFileSync(new URL('../fixtures/legacy-agent-testing.json',import.meta.url)));
const schemas=new Map();
for(const name of ['suite','batch']){
 const ajv=new Ajv2020({strict:false});
 ajv.addFormat('uuid',/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i);
 schemas.set(name,ajv.compile(JSON.parse(readFileSync(new URL(`../schemas/legacy-agent-test-${name}.schema.json`,import.meta.url)))));
}
for(const sample of fixture.validationCases)test('shared Java/TypeScript testing wire contract: '+sample.name,()=>{
 assert.equal(schemas.get(sample.schema)(sample.input),sample.wireValid);
 if(sample.wireValid!==sample.zodValid)assert.ok(sample.refinement,'A domain refinement must not be represented as JSON Schema rejection');
});
test('actual TypeScript suite/batch refinements and case evaluation match shared fixtures',()=>{
 const child=spawnSync(process.execPath,['--experimental-strip-types',fileURLToPath(new URL('./helpers/agent-testing-zod.mjs',import.meta.url))],{encoding:'utf8',timeout:15000});
 assert.equal(child.status,0,`Cannot execute shared TypeScript contract. Install studio-contracts declared dependencies first.\n${child.stderr}`);
 const actual=JSON.parse(child.stdout);
 assert.deepEqual(actual.validation,fixture.validationCases.map(sample=>({name:sample.name,valid:sample.zodValid})));
 assert.deepEqual(actual.evaluation,fixture.evaluationCases.map(sample=>({name:sample.name,result:sample.expected})));
});
