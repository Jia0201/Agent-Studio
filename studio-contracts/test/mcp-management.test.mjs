import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import Ajv2020 from 'ajv/dist/2020.js';
const validators=new Map(['scope','call','internal'].map(name=>[name,new Ajv2020({strict:false}).compile(JSON.parse(readFileSync(new URL(`../schemas/mcp-management-${name}.v1.schema.json`,import.meta.url))))]));
for(const sample of JSON.parse(readFileSync(new URL('../fixtures/mcp-management.json',import.meta.url))).cases){test('MCP management shared contract: '+sample.name,()=>{assert.equal(validators.get(sample.schema)(sample.input),sample.valid);});}
