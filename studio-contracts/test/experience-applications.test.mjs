import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {spawnSync} from 'node:child_process';
import {fileURLToPath} from 'node:url';
import Ajv from 'ajv/dist/2020.js';
const fixture=JSON.parse(readFileSync(new URL('../fixtures/experience-applications.json',import.meta.url)));
const validators={};for(const name of ['draft','publish','unpublish']){const ajv=new Ajv({strict:false});ajv.addFormat('uuid',/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i);validators[name]=ajv.compile(JSON.parse(readFileSync(new URL(`../schemas/experience-${name}.schema.json`,import.meta.url))));}
test('experience management wire schemas cover same Java/TypeScript fixtures',()=>{for(const sample of fixture)assert.equal(validators[sample.schema](sample.input),sample.wireValid,sample.name);});
test('actual TypeScript validates exact origins and decimal long revisions without Number coercion',()=>{
 const child=spawnSync(process.execPath,['--experimental-strip-types',fileURLToPath(new URL('./helpers/experience-applications-zod.mjs',import.meta.url))],{encoding:'utf8',timeout:15000});assert.equal(child.status,0,child.stderr);assert.deepEqual(JSON.parse(child.stdout),fixture.map(sample=>({name:sample.name,valid:sample.valid})));
});
test('experience detail and page examples conform to response schemas',()=>{
 const examples=JSON.parse(readFileSync(new URL('../fixtures/experience-responses.json',import.meta.url)));
 for(const name of ['detail','page']){const ajv=new Ajv({strict:false,validateFormats:false});const validate=ajv.compile(JSON.parse(readFileSync(new URL(`../schemas/experience-${name}.schema.json`,import.meta.url))));assert.equal(validate(examples[name]),true,JSON.stringify(validate.errors));if(name==='detail')assert.equal(validate(examples.publishedDetail),true,JSON.stringify(validate.errors));}
});
