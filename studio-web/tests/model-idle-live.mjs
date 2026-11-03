// Read-only verification: restores an existing completed conversation and observes browser SSE/idle traffic.
import {chromium,expect} from '@playwright/test';
import {readFile,writeFile,mkdir} from 'node:fs/promises';
import {createHash} from 'node:crypto';
import path from 'node:path';
const baseline=process.argv[2];if(!baseline)throw Error('Usage: node tests/model-idle-live.mjs output/model-java/<timestamp>/report.json');
const previous=JSON.parse(await readFile(baseline,'utf8')),runId=previous.runs[0].id;
const output=path.resolve('output/model-idle',new Date().toISOString().replaceAll(':','-'));await mkdir(output,{recursive:true});
const hash=async p=>createHash('sha256').update(await readFile(p)).digest('hex');
const report={startedAt:new Date().toISOString(),profile:'controlled-model-read-only',sourceReport:path.resolve(baseline),runId,jarSha256:await hash('../studio-platform-java/target/studio-platform-java-0.1.0.jar'),scriptSha256:await hash('tests/model-idle-live.mjs'),requests:[]};
const browser=await chromium.launch({channel:'chrome',headless:true}),context=await browser.newContext({storageState:path.resolve('../.local/v2-runtime/requested-browser-state.json'),viewport:{width:1440,height:900},deviceScaleFactor:1}),page=await context.newPage();page.setDefaultTimeout(30000);
page.on('request',r=>{const u=new URL(r.url());if(u.pathname.startsWith('/api/'))report.requests.push({method:r.method(),path:u.pathname,at:Date.now()});});
try{
 const response=await context.request.get('http://127.0.0.1:5180/api/runs/'+runId);expect(response.status()).toBe(200);const run=await response.json();expect(run.status).toBe('succeeded');
 await page.goto('http://127.0.0.1:5180/#/observability/history');const row=page.locator('.history-row').filter({hasText:run.snapshot.input});await expect(row).toBeVisible();await row.getByRole('button',{name:'继续对话',exact:true}).click();await expect(page.locator(`[data-testid="run-${runId}"]`)).toHaveAttribute('data-status','succeeded');
 report.sse=await page.evaluate(id=>new Promise((resolve,reject)=>{const events=[],source=new EventSource('/api/runs/'+id+'/events');const timer=setTimeout(()=>{source.close();reject(Error('SSE terminal not received'));},10000);source.onmessage=e=>{const event=JSON.parse(e.data);events.push({id:event.id,type:event.type});if(['succeeded','failed','cancelled','submitting_unknown'].includes(event.type)){source.close();clearTimeout(timer);resolve({events,closed:source.readyState===EventSource.CLOSED});}};source.onerror=()=>{source.close();clearTimeout(timer);reject(Error('SSE failed'));};}),runId);
 expect(report.sse.closed).toBe(true);expect(report.sse.events.at(-1).type).toBe('succeeded');
 const start=Date.now();await page.waitForTimeout(10000);report.idleDurationMs=Date.now()-start;report.idleRequests=report.requests.filter(r=>r.at>=start);report.idleRunRequests=report.idleRequests.filter(r=>r.path.startsWith('/api/runs'));expect(report.idleRunRequests).toHaveLength(0);
 await page.screenshot({path:path.join(output,'completed-idle-1440.png')});report.result='pass';
}catch(error){report.result='failed';report.error=String(error.message).slice(0,3000);await page.screenshot({path:path.join(output,'failure.png')}).catch(()=>{});process.exitCode=1;}
finally{report.endedAt=new Date().toISOString();await writeFile(path.join(output,'report.json'),JSON.stringify(report,null,2));await browser.close();console.log(JSON.stringify({result:report.result,output,idleDurationMs:report.idleDurationMs,idleRunRequests:report.idleRunRequests?.length,error:report.error}));}
