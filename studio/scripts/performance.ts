import { randomUUID } from 'node:crypto';
import { mkdir, readFile, writeFile } from 'node:fs/promises';
import { resolve } from 'node:path';
import { cpus, platform, arch } from 'node:os';
import { performance, monitorEventLoopDelay } from 'node:perf_hooks';
import { inArray, isNull } from 'drizzle-orm';
import { createApp } from '../apps/api/server';
import { initializeAdmin } from '../apps/api/auth';
import { Engine } from '../apps/worker/engine';
import { activeStatuses, isActive, type RunView, type Status, type StudioEvent } from '../packages/contracts/index';
import { sha256 } from '../packages/domain/security';
import { parseEnv } from '../packages/domain/env';
import { parseSSE } from '../packages/model-executor/sse';
import { attempts, outbox } from '../packages/database/index';
import { loadEnvironment, seedCatalog, testPhone, testPassword } from './cli';
import { startMockProvider } from '../tests/fixtures/mock-provider';

type Sample={elapsedMs:number;rssBytes:number;heapUsedBytes:number;externalBytes:number;arrayBufferBytes:number;activeClients:number};
type RunMetric={id:string|null;attemptId:string|null;lane:number;status:string;httpStatus:number|null;submittedAt:string;apiSubmitMs:number|null;firstTextMs:number|null;completionMs:number|null;queueWaitMs:number|null;providerMs:number|null;upstreamRequests:number;usageKnown:boolean;errorCode:string|null};
type AttemptTiming={id:string;createdAt:string;startedAt:string|null;completedAt:string|null};
type ClockCalibration={localMidpointMs:number;serverAheadByMs:number;roundTripMs:number;uncertaintyMs:number};
class LocalRequestError extends Error {constructor(public code:string,public httpStatus:number|null=null){super(code);}}
const quantiles=(values:(number|null)[])=>{const sorted=values.filter((v):v is number=>v!==null&&Number.isFinite(v)).sort((a,b)=>a-b);const pick=(p:number)=>sorted.length?Number(sorted[Math.max(0,Math.ceil(sorted.length*p)-1)].toFixed(2)):null;return {count:sorted.length,min:pick(0),p50:pick(0.5),p95:pick(0.95),max:pick(1)};};
const milliseconds=(value:number)=>Number(value.toFixed(2));

/** 20 个客户端持续提交本地 Mock 文本 Run；只在私密配置确认的隔离测试目标中运行。 */
async function main(){
  const argument=process.argv.slice(2).find(a=>a.startsWith('--duration-seconds='));
  const seconds=argument?Number(argument.split('=')[1]):60;
  if(!Number.isInteger(seconds)||seconds<1||seconds>120)throw new Error('持续时间必须为 1–120 秒，正式基线使用默认 60 秒');
  const original=loadEnvironment(true);
  if(original.TEST_DATABASE_CONFIRMED!==original.MYSQL_DATABASE||!original.REDIS_KEY_PREFIX.startsWith('ai-studio:test:')||!original.MOCK_PROVIDER_ENABLED||!original.TEST_CAPTCHA_ENABLED||original.LIVE_TEST_ENABLED)throw new Error('性能测试必须使用已确认的隔离测试目标、测试验证码和本地 Mock，且关闭 LIVE');
  const batchId=randomUUID(),stamp=new Date().toISOString().replace(/[:.]/g,'-'),directory=resolve('output/performance',stamp);
  const env=parseEnv({...Object.fromEntries(Object.entries(original).filter(([,value])=>value!==undefined).map(([key,value])=>[key,String(value)])),REDIS_KEY_PREFIX:`ai-studio:test:perf-${batchId.slice(0,12)}`});
  await mkdir(directory,{recursive:true,mode:0o700});
  const startedAt=new Date().toISOString();
  let system:Awaited<ReturnType<typeof createApp>>|undefined,mock:Awaited<ReturnType<typeof startMockProvider>>|undefined,engine:Engine|undefined;
  let accountId:string|null=null,workspaceId:string|null=null,baseUrl='',cookie='';
  const jar=new Map<string,string>(),metrics:RunMetric[]=[],samples:Sample[]=[],apiDurations:number[]=[],snapshotDurations:number[]=[];
  let httpRequests=0,sseConnections=0,activeClients=0,peakClients=0,loadStarted=0,loadFinished=0,completedClients=0,setupError:string|null=null;
  let sampleTimer:ReturnType<typeof setInterval>|undefined,progressTimer:ReturnType<typeof setInterval>|undefined;
  let clockStart:ClockCalibration|null=null,clockEnd:ClockCalibration|null=null;
  const eventLoop=monitorEventLoopDelay({resolution:20});let cpuStart=process.cpuUsage(),cpuEnd=cpuStart;
  const request=async(method:'GET'|'POST',path:string,payload?:unknown)=>{
    const began=performance.now();httpRequests++;
    const response=await fetch(baseUrl+path,{method,signal:AbortSignal.timeout(45000),headers:{origin:env.WEB_ORIGIN,'x-studio-request':'1',cookie,...(payload===undefined?{}:{'content-type':'application/json'})},...(payload===undefined?{}:{body:JSON.stringify(payload)})});
    for(const raw of response.headers.getSetCookie()){const pair=raw.split(';',1)[0],index=pair.indexOf('=');jar.set(pair.slice(0,index),pair.slice(index+1));}cookie=[...jar].map(([key,value])=>`${key}=${value}`).join('; ');
    const body=await response.json() as unknown;const elapsed=performance.now()-began;
    if(!response.ok)throw new LocalRequestError('LOCAL_API_HTTP_ERROR',response.status);
    return {body,elapsed};
  };
  const sample=()=>{const value=process.memoryUsage();samples.push({elapsedMs:milliseconds(performance.now()-loadStarted),rssBytes:value.rss,heapUsedBytes:value.heapUsed,externalBytes:value.external,arrayBufferBytes:value.arrayBuffers,activeClients});};
  const calibrateClock=async()=>{
    const readings:ClockCalibration[]=[];
    for(let i=0;i<3;i++){const before=Date.now(),[rows]=await system!.pool.query('SELECT UTC_TIMESTAMP(3) AS server_now'),after=Date.now(),server=(rows as {server_now:Date}[])[0].server_now;
      if(!(server instanceof Date)||!Number.isFinite(server.getTime()))throw new LocalRequestError('CLOCK_CALIBRATION_INVALID');
      readings.push({localMidpointMs:(before+after)/2,serverAheadByMs:server.getTime()-(before+after)/2,roundTripMs:after-before,uncertaintyMs:(after-before)/2});
    }
    // 取最短往返样本减小网络不对称误差，保留 RTT/2 作为估计的不确定范围。
    return readings.sort((a,b)=>a.roundTripMs-b.roundTripMs)[0];
  };
  try{
    // 先占用唯一 Mock 端口；若 E2E 仍在运行，只失败退出，不接管或终止任何现有进程。
    mock=await startMockProvider(4319);system=await createApp(env);baseUrl=await system.app.listen({host:'127.0.0.1',port:0});
    const preexisting=await system.db.select({id:attempts.id}).from(attempts).where(inArray(attempts.status,[...activeStatuses]));
    if(preexisting.length)throw new LocalRequestError('EXISTING_ACTIVE_TEST_RUNS');
    const pendingOutbox=await system.db.select({id:outbox.id}).from(outbox).where(isNull(outbox.deliveredAt)).limit(1);
    if(pendingOutbox.length)throw new LocalRequestError('EXISTING_UNDELIVERED_TEST_OUTBOX');
    const phone=testPhone(),password=testPassword(),account=await initializeAdmin(system.db,phone,password,`性能测试 ${batchId}`);accountId=account.userId;workspaceId=account.workspaceId;
    const catalog=await seedCatalog(system.db,env,workspaceId,mock.baseUrl),deployment=catalog.deployments.find(d=>d.config.capabilities.operations.includes('chat')&&d.name.endsWith('A'));
    if(!deployment||deployment.config.model!=='mock-chat')throw new LocalRequestError('MOCK_CATALOG_INVALID');
    const challenge=(await request('GET','/api/auth/captcha')).body as {challengeId:string};
    await request('POST','/api/auth/login/password',{phone,password,challengeId:challenge.challengeId,captcha:'T3ST'});
    engine=new Engine(system.db,env);await engine.start();
    // 一次只读请求确认登录、真实 API 与 Cookie 会话，再开始计时。
    await request('GET','/api/auth/me');clockStart=await calibrateClock();httpRequests=0;
    console.log('性能验证开始：20 个并发客户端、60 秒默认提交窗口；上游仅为本地 Mock。');
    loadStarted=performance.now();cpuStart=process.cpuUsage();eventLoop.enable();sample();
    sampleTimer=setInterval(sample,1000);progressTimer=setInterval(()=>console.log(`性能采样：已完成 ${completedClients} 个逻辑运行，当前 ${activeClients} 个客户端在途。`),10000);
    const until=loadStarted+seconds*1000;
    async function lane(number:number){
      while(performance.now()<until){
        const began=performance.now(),marker=`性能验证 ${batchId} ${randomUUID()}`;
        const metric:RunMetric={id:null,attemptId:null,lane:number,status:'not_submitted',httpStatus:null,submittedAt:new Date().toISOString(),apiSubmitMs:null,firstTextMs:null,completionMs:null,queueWaitMs:null,providerMs:null,upstreamRequests:0,usageKnown:false,errorCode:null};
        metrics.push(metric);activeClients++;peakClients=Math.max(peakClients,activeClients);
        const controller=new AbortController(),deadline=setTimeout(()=>controller.abort(),180000);
        try{
          const submitted=await request('POST','/api/runs',{idempotencyKey:randomUUID(),input:marker,operation:'chat',mode:'experiment',attachments:[],variants:[{side:'A',deploymentId:deployment!.id,parameters:{}}]});
          metric.apiSubmitMs=milliseconds(submitted.elapsed);apiDurations.push(submitted.elapsed);metric.httpStatus=200;
          const runs=submitted.body as RunView[];if(runs.length!==1||runs[0].snapshot.protocol!=='mock'||runs[0].snapshot.baseUrl!==mock!.baseUrl)throw new LocalRequestError('UNEXPECTED_RUN_OR_PROVIDER');
          const run=runs[0];metric.id=run.id;metric.attemptId=run.attemptId;metric.status=run.status;
          sseConnections++;
          const stream=await fetch(`${baseUrl}/api/runs/${run.id}/events`,{headers:{cookie},signal:controller.signal});
          if(!stream.ok||!stream.body)throw new LocalRequestError('SSE_OPEN_FAILED',stream.status);
          for await(const message of parseSSE(stream.body)){
            const event=JSON.parse(message.data) as StudioEvent;
            if(event.type==='text.delta'&&metric.firstTextMs===null&&event.data&&typeof event.data==='object'&&'text' in event.data&&event.data.text)metric.firstTextMs=milliseconds(performance.now()-began);
            if(event.type==='run.status'&&event.data&&typeof event.data==='object'&&'status' in event.data){metric.status=String(event.data.status);if(!isActive(metric.status)){metric.completionMs=milliseconds(performance.now()-began);break;}}
          }
          controller.abort();
          const finalResponse=await request('GET',`/api/runs/${run.id}`);snapshotDurations.push(finalResponse.elapsed);
          const final=finalResponse.body as Omit<RunView,'attempts'>&{attempts:AttemptTiming[]};metric.status=final.status;metric.usageKnown=final.usage?.totalTokens!==null&&final.usage?.totalTokens!==undefined;
          const attempt=final.attempts.find(a=>a.id===metric.attemptId);
          if(attempt?.startedAt)metric.queueWaitMs=new Date(attempt.startedAt).getTime()-new Date(attempt.createdAt).getTime();
          const calls=mock!.records.filter(r=>r.path==='/v1/chat/completions'&&JSON.stringify(r.body).includes(marker));metric.upstreamRequests=calls.length;
          if(calls.length===1&&calls[0].finishedAt)metric.providerMs=calls[0].finishedAt-calls[0].startedAt;
          if(final.status!=='succeeded'||metric.firstTextMs===null||metric.completionMs===null||!metric.usageKnown||metric.upstreamRequests!==1||!final.text.includes('你好🌍'))throw new LocalRequestError('RUN_COMPLETENESS_CHECK_FAILED');
        }catch(error){
          metric.errorCode=error instanceof LocalRequestError?error.code:'CLIENT_TIMEOUT_OR_CONNECTION_FAILURE';metric.httpStatus=error instanceof LocalRequestError?error.httpStatus:metric.httpStatus;
          if(metric.id&&isActive(metric.status)){await request('POST',`/api/runs/${metric.id}/cancel`,{}).catch(()=>{});metric.status='cancel_requested' satisfies Status;}
          break;
        }finally{controller.abort();clearTimeout(deadline);activeClients--;completedClients++;}
      }
    }
    await Promise.all(Array.from({length:20},(_value,index)=>lane(index+1)));
    loadFinished=performance.now();cpuEnd=process.cpuUsage(cpuStart);sample();eventLoop.disable();clockEnd=await calibrateClock();
    await request('POST','/api/auth/logout',{});
  }catch(error){setupError=error instanceof LocalRequestError?error.code:(error as NodeJS.ErrnoException).code==='EADDRINUSE'?'MOCK_PORT_IN_USE':'PERFORMANCE_SETUP_OR_RUNTIME_FAILED';process.exitCode=1;}
  finally{
    if(sampleTimer)clearInterval(sampleTimer);if(progressTimer)clearInterval(progressTimer);eventLoop.disable();
    await engine?.close().catch(()=>{setupError??='WORKER_SHUTDOWN_FAILED';});
    await system?.app.close().catch(()=>{setupError??='API_SHUTDOWN_FAILED';});
    await mock?.close().catch(()=>{setupError??='MOCK_SHUTDOWN_FAILED';});
    const successful=metrics.filter(r=>r.status==='succeeded'&&r.errorCode===null).length;
    const state=setupError?'BLOCKED':successful===metrics.length&&metrics.length>=20?'PASS':'FAIL';if(state!=='PASS')process.exitCode=1;
    const sourcePaths=['scripts/performance.ts','apps/api/server.ts','apps/api/service.ts','apps/worker/engine.ts','packages/model-executor/index.ts','tests/fixtures/mock-provider.ts'];
    const sources=await Promise.all(sourcePaths.map(async path=>({path,sha256:sha256(await readFile(path))})));
    const calibratedRuns=metrics.map(run=>{
      if(run.queueWaitMs===null||!clockStart||!clockEnd)return {...run,queueWaitClockAdjustedMs:null};
      const ratio=Math.max(0,Math.min(1,(new Date(run.submittedAt).getTime()-clockStart.localMidpointMs)/(clockEnd.localMidpointMs-clockStart.localMidpointMs)));
      const offset=clockStart.serverAheadByMs+(clockEnd.serverAheadByMs-clockStart.serverAheadByMs)*ratio;
      return {...run,queueWaitClockAdjustedMs:milliseconds(run.queueWaitMs+offset)};
    });
    const report={caseId:'PERF-01',coverage:'仅20并发API/Worker负载子场景；浏览器双流及大量历史性能须单独验收',state,startedAt,finishedAt:new Date().toISOString(),batchId,setupError,
      conditions:{concurrency:20,submissionWindowSeconds:seconds,observedDurationMs:loadStarted&&loadFinished?milliseconds(loadFinished-loadStarted):null,upstream:'仅本地 Mock HTTP；不是厂商 API 联调或收费调用',database:'私密测试目标',redisDb:'私密测试目标',redisPrefix:env.REDIS_KEY_PREFIX,accountId,workspaceId,workerConcurrency:8,network:'API与Mock均仅监听127.0.0.1；数据库和Redis使用已授权测试服务',processLayout:'负载客户端、API、Engine和Mock在同一个Node进程，真实HTTP与BullMQ；不含浏览器'},
      environment:{node:process.version,os:platform(),architecture:arch(),logicalCpus:cpus().length,lockfileSha256:sha256(await readFile('pnpm-lock.yaml')),sources},
      summary:{logicalRuns:metrics.length,successful,failed:metrics.filter(r=>r.errorCode!==null).length,httpRequests,sseConnections,peakConcurrentClients:peakClients,upstreamChatRequests:mock?.records.filter(r=>r.path==='/v1/chat/completions').length??0,statuses:metrics.reduce<Record<string,number>>((counts,r)=>{counts[r.status]=(counts[r.status]??0)+1;return counts;},{})},
      latencyMs:{apiSubmit:quantiles(apiDurations),apiFinalSnapshot:quantiles(snapshotDurations),queueWait:quantiles(metrics.map(r=>r.queueWaitMs)),queueWaitClockAdjusted:quantiles(calibratedRuns.map(r=>r.queueWaitClockAdjustedMs)),firstTextObserved:quantiles(metrics.map(r=>r.firstTextMs)),completionObserved:quantiles(metrics.map(r=>r.completionMs)),mockProvider:quantiles(metrics.map(r=>r.providerMs))},
      clockCalibration:{start:clockStart,end:clockEnd,rawNegativeQueueSamples:metrics.filter(r=>r.queueWaitMs!==null&&r.queueWaitMs<0).length,adjustedNegativeQueueSamples:calibratedRuns.filter(r=>r.queueWaitClockAdjustedMs!==null&&r.queueWaitClockAdjustedMs<0).length,method:'窗口前后各读3次MySQL UTC_TIMESTAMP(3)，采用最小RTT样本及本机发送接收中点估计时差；按提交时间线性插值，不修改系统/数据库时钟，不将负数裁为0'},
      resources:{rssPeakBytes:samples.length?Math.max(...samples.map(s=>s.rssBytes)):null,heapUsedPeakBytes:samples.length?Math.max(...samples.map(s=>s.heapUsedBytes)):null,rssChangeBytes:samples.length?samples.at(-1)!.rssBytes-samples[0].rssBytes:null,cpuUserMs:cpuEnd.user/1000,cpuSystemMs:cpuEnd.system/1000,eventLoopDelayP50Ms:Number.isFinite(eventLoop.percentile(50))?milliseconds(eventLoop.percentile(50)/1e6):null,eventLoopDelayP95Ms:Number.isFinite(eventLoop.percentile(95))?milliseconds(eventLoop.percentile(95)/1e6):null,samples},
      interpretation:'这里只建立实测基线，没有设置或声称达到生产 SLA。首字与完成延迟从提交开始计时，包含远程数据库、队列、Mock与SSE轮询开销；queueWait保留跨时钟原始差值，queueWaitClockAdjusted为校准估计，仍有校准RTT/2误差，不是精确单向耗时。Mock为断言保留内存调用记录，60秒内存变化不能证明长期无泄漏。测试数据保留用于复核，未清库、清Redis或删除共享对象。',runs:calibratedRuns};
    const output=resolve(directory,'results.json');await writeFile(output,JSON.stringify(report,null,2)+'\n',{mode:0o600,flag:'wx'});
    console.log(`性能验证 ${state}：${successful}/${metrics.length} 个逻辑运行完成。证据：${output}`);
  }
}
main().catch(()=>{console.error('性能脚本未完成；请核对隔离配置和输出目录。错误不会回显秘密。');process.exitCode=1;});
