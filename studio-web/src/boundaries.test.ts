import {test} from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync,readdirSync} from 'node:fs';
import {resolve,dirname,relative} from 'node:path';
const root=resolve(import.meta.dirname,'..');
function sources(directory:string):string[]{return readdirSync(directory,{withFileTypes:true}).flatMap(entry=>entry.isDirectory()?sources(resolve(directory,entry.name)):/\.(?:ts|tsx)$/.test(entry.name)?[resolve(directory,entry.name)]:[]);}
test('frontend relative imports stay inside its own independently built project',()=>{
 for(const file of sources(resolve(root,'src')))for(const match of readFileSync(file,'utf8').matchAll(/(?:from\s*|import\s*\()(['"])([^'"]+)\1/g)){
  const specifier=match[2];if(!specifier.startsWith('.'))continue;
  assert.ok(!relative(root,resolve(dirname(file),specifier)).startsWith('..'),`${relative(root,file)} imports external business source ${specifier}`);
 }
});
test('full workbench remains the default; Java validation has a separate document',()=>{
 assert.match(readFileSync(resolve(root,'index.html'),'utf8'),/src="\/src\/workbench\/main.tsx"/);
 assert.match(readFileSync(resolve(root,'java.html'),'utf8'),/src="\/src\/main.tsx"/);
});
