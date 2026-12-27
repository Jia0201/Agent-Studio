import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {test} from 'node:test';
import Ajv2020 from 'ajv/dist/2020.js';

const read = path => JSON.parse(readFileSync(new URL('../' + path, import.meta.url)));
const ajv = new Ajv2020().addSchema(read('schemas/tool-configuration.v1.schema.json'), 'tool');
const validate = ajv.getSchema('tool');
const fixture = read('fixtures/tool-configuration.json');

test('workspace tools separate HTTP configuration from single-file source', () => {
  assert.ok(validate(fixture));
  const {url, method, ...base} = fixture;
  for (const [kind,source] of [
    ['python','def main(input): return input'],
    ['node','function main(input) {return input;}'],
    ['java','class Main { static Object main(com.fasterxml.jackson.databind.JsonNode input) {return input;} }']
  ]) {
    assert.ok(validate({...base,kind,source}));
    assert.ok(!validate({...fixture,kind,source}));
    assert.ok(!validate({...base,kind,source,contentType:'application/json'}));
    assert.ok(!validate({...base,kind,source,fileField:'attachment'}));
  }
  for(const patch of [{source:'x'}, {url:url+'?x=1'}, {kind:'other'}, {functionName:'studio_test'},
      {method:'PATCH'}, {method:'HEAD'}, {method:'post'}, {method:undefined}, {url:undefined},
      {inputSchema:{type:'string'}}, {inputSchema:{type:'object',$ref:'anything'}}])
    assert.ok(!validate({...fixture,...patch}));
});

test('HTTP tools accept four methods, with an optional encoding only for POST', () => {
  const contentTypes = ['application/json', 'multipart/form-data', 'application/x-www-form-urlencoded'];
  for (const method of ['GET','POST','PUT','DELETE']) {
    assert.ok(validate({...fixture,method}), method);
    for (const contentType of contentTypes)
      assert.equal(validate({...fixture,method,contentType}), method === 'POST', method + ' ' + contentType);
  }
  for (const contentType of [null, '', 'text/plain', 'application/json; charset=utf-8',
      'multipart/form-data; boundary=from-user', 'form-data'])
    assert.ok(!validate({...fixture,method:'POST',contentType}));
});

test('all HTTP methods accept repeated and distinct whole-segment path placeholders', () => {
  const url = 'https://orders.example.invalid/teams/{team-id}/orders/{orderId}/copies/{orderId}';
  for (const method of ['GET', 'POST', 'PUT', 'DELETE'])
    assert.ok(validate({...fixture, method, url}), method);
  assert.ok(validate({...fixture, url:'http://127.0.0.1:1234/{_item}/'}));
  assert.ok(validate({...fixture, url:fixture.url + '/{_' + 'a'.repeat(63) + '}'}));
  for (const bad of ['https://{host}/orders','https://orders.example.invalid:{port}/orders',
      fixture.url + '?q={id}', fixture.url + '#{id}', ...[
        'order-{id}', '{id}.json', '{a}{b}', '{', 'id}', '{}', '{1id}', '{a.b}', '{a b}',
        '{' + 'a'.repeat(65) + '}', '%7Bid%7D'
      ].map(segment => fixture.url + '/' + segment)])
    assert.ok(!validate({...fixture, url:bad}), bad);
});

test('path arguments accept nonblank scalar values before segment encoding', () => {
  const valid = ajv.getSchema('tool#/$defs/pathArgument');
  for (const value of ['北京 A', 'v1.2', 'a?b#c', 0, -0.25, false, true])
    assert.ok(valid(value), JSON.stringify(value));
  for (const value of [undefined, null, [], {}, '', ' ', '.', '..', ' .. ', 'a/b', 'a\\b', '%2f', '10%',
      'a\nb', 'a\u0000', 'a\u007f', 'a\u009f'])
    assert.ok(!valid(value), JSON.stringify(value));
});

test('a form describes repeated values as an array and never stores file bytes or a boundary', () => {
  const form = {...fixture,method:'POST',contentType:'multipart/form-data',inputSchema:{
    type:'object',
    properties:{tag:{type:'array',items:{type:'string'}},quantity:{type:'integer'},active:{type:'boolean'}},
    required:['quantity'],additionalProperties:false
  }};
  assert.ok(validate(form));
  assert.ok(validate({...form,contentType:'application/x-www-form-urlencoded'}));
  for (const patch of [{boundary:'custom'}, {files:[]}, {headers:{'Content-Type':'text/plain'}}])
    assert.ok(!validate({...form,...patch}));
});

test('only multipart POST can reserve a file field', () => {
  const upload = {...fixture, method:'POST', contentType:'multipart/form-data', fileField:'order-files'};
  assert.ok(validate(upload));
  assert.ok(validate({...upload, fileField:'_' + '1'.repeat(63)}));
  for (const fileField of [null, '', '1file', 'foo.bar', 'files[]', 'a'.repeat(65)])
    assert.ok(!validate({...upload, fileField}));
  for (const method of ['GET','PUT','DELETE'])
    assert.ok(!validate({...fixture, method, fileField:'files'}));
  for (const contentType of [undefined, 'application/json', 'application/x-www-form-urlencoded'])
    assert.ok(!validate({...upload, contentType}));
  assert.ok(!validate({...upload,files:[{name:'sample.txt',contentBase64:'QQ=='}]}));
});

test('workspace tests upload files separately and only for a file-enabled revision', () => {
  const ordinary = ajv.getSchema('tool#/$defs/testRequest');
  const upload = ajv.getSchema('tool#/$defs/fileTestRequest');
  const plain = {expectedRevision:'7', arguments:{orderId:'A1'}};
  const file = {name:'回执.txt', contentBase64:'QQ=='};
  const batch = Array.from({length:8}, (_, i) => ({name:i+'.txt',contentBase64:''}));
  assert.ok(ordinary(plain));
  assert.ok(!ordinary({...plain, files:[file]}));
  assert.ok(!upload(plain));
  assert.ok(upload({...plain, files:[file]}));
  assert.ok(upload({...plain, files:batch}));
  for (const files of [[], [...batch,file], [file,file], [{name:file.name}], [{...file,url:'x'}],
      [{...file,contentBase64:'***'}], [{...file,contentBase64:'A'.repeat(1_398_108)}],
      [{...file,name:'../sample.txt'}], [{...file,name:'https://example.invalid/file.txt'}]])
    assert.ok(!upload({...plain,files}));
});

test('agent file arguments select local attachment names only', () => {
  const select = ajv.getSchema('tool#/$defs/agentFileSelection');
  assert.ok(select(['一月报表.csv','二月报表.csv']));
  for (const names of ['one.txt', [], ['a.pdf','a.pdf'], Array.from({length:9}, (_, i) => i+'.txt'),
      ['../file.txt'], ['C:\\temp\\file.txt'], ['https://example.invalid/a.txt'], [{name:'a.txt',contentBase64:''}]])
    assert.ok(!select(names));
});

test('documented multipart examples keep file data separate from configuration and business input', () => {
  const doc = readFileSync(new URL('../docs/tool-connections.md', import.meta.url), 'utf8');
  const [configuration, run] = [...doc.matchAll(/```json\s+([\s\S]*?)```/g)].map(match => JSON.parse(match[1]));
  assert.ok(validate(configuration));
  assert.ok(ajv.getSchema('tool#/$defs/fileTestRequest')(run));
  assert.ok(ajv.compile(configuration.inputSchema)(run.arguments));
  assert.ok(configuration.url.endsWith('/{orderId}/receipts'));
  assert.ok(ajv.getSchema('tool#/$defs/pathArgument')(run.arguments.orderId));
  assert.ok(!configuration.url.includes('{' + configuration.fileField + '}'));
  assert.ok(!(configuration.fileField in configuration.inputSchema.properties));
  assert.ok(!(configuration.fileField in run.arguments));
  assert.ok(ajv.getSchema('tool#/$defs/agentFileSelection')(run.files.map(f => f.name)));
});
