import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {createHash} from 'node:crypto';
import Ajv2020 from 'ajv/dist/2020.js';
const fixture=JSON.parse(readFileSync(new URL('../fixtures/legacy-skill-package.json',import.meta.url)));
const schema=JSON.parse(readFileSync(new URL('../schemas/legacy-skill-package.schema.json',import.meta.url)));
const valid=new Ajv2020({strict:true}).compile(schema);
for(const sample of fixture.cases)test(`Skill package wire: ${sample.name}`,()=>assert.equal(valid({...fixture.base,...sample.patch}),sample.valid,JSON.stringify(valid.errors)));
test('Skill package SHA-256 matches the same Java fixture',()=>{
 const digest=value=>createHash('sha256').update(value).digest('hex');
 for(const file of fixture.base.files)assert.equal(digest(Buffer.from(file.contentBase64,'base64')),file.sha256);
 const manifest=fixture.base.files.map(({path,sha256})=>({path,sha256})).sort((a,b)=>a.path<b.path?-1:a.path>b.path?1:0);
 assert.equal(digest(JSON.stringify(manifest)),fixture.base.packageHash);
});
