// Read-only follow-up against records created by permissions-resources-live.mjs.
import {request,expect} from '@playwright/test';
import {readFile,writeFile,mkdir} from 'node:fs/promises';
import {createHash} from 'node:crypto';
import path from 'node:path';
const output=path.resolve('output/pagination',new Date().toISOString().replaceAll(':','-'));await mkdir(output,{recursive:true});
const hash=async f=>createHash('sha256').update(await readFile(f)).digest('hex');
const report={startedAt:new Date().toISOString(),scriptSha256:await hash('tests/pagination-live.mjs'),jarSha256:await hash('../studio-platform-java/target/studio-platform-java-0.1.0.jar'),checks:[]};
const api=await request.newContext({storageState:'../.local/v2-runtime/workbench-browser-state.json'});
async function page(query){const r=await api.get('http://127.0.0.1:5180/api/prompt-templates?'+new URLSearchParams(query));expect(r.status()).toBe(200);return r.json();}
try{const sample=await page({search:'pagination-Java 版本模板',sort:'name',limit:'1'});expect(sample.items.length).toBe(1);const prefix=sample.items[0].name.slice(0,-1),query={search:prefix,operation:'agent',sort:'name',limit:'2'};const first=await page(query),second=await page({...query,cursor:first.nextCursor});expect(first.items.length).toBe(2);expect(second.items.length).toBe(1);expect(second.nextCursor).toBeNull();const ids=[...first.items,...second.items].map(i=>i.id);expect(new Set(ids).size).toBe(3);expect(first.items.some(a=>second.items.some(b=>a.id===b.id))).toBe(false);report.checks.push('real MySQL filters returned 2 then 1 rows','page ID intersection empty; total exactly 3 unique IDs; final cursor null');report.result='pass';}catch(e){report.result='failed';report.error=e.message;process.exitCode=1;}finally{report.endedAt=new Date().toISOString();await writeFile(path.join(output,'report.json'),JSON.stringify(report,null,2));console.log(JSON.stringify({result:report.result,output,checks:report.checks,error:report.error}));await api.dispose();}
