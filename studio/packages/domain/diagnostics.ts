import {AsyncLocalStorage} from 'node:async_hooks';
import {tracingChannel} from 'node:diagnostics_channel';

export type DiagnosticLogger={info:(data:object,message:string)=>void;warn:(data:object,message:string)=>void;error:(data:object,message:string)=>void};
export const diagnosticContext=new AsyncLocalStorage<{requestId?:string;runId?:string;log:DiagnosticLogger}>();
const code=(value:unknown)=>typeof value==='string'&&/^[A-Za-z_][A-Za-z0-9_.:-]{0,95}$/.test(value)?value:undefined;
/** Drizzle wraps the useful driver error. Do not log its SQL-bearing message/stack header. */
export function safeErrorDetails(error:unknown){
  const causes:Record<string,unknown>[]=[];const seen=new Set<unknown>();let current=error;
  while(current&&typeof current==='object'&&!seen.has(current)&&causes.length<5){
    seen.add(current);const e=current as {name?:unknown;code?:unknown;errno?:unknown;sqlState?:unknown;syscall?:unknown;cause?:unknown;stack?:unknown};
    causes.push({name:code(e.name)??'Error',code:code(e.code),errno:typeof e.errno==='number'?e.errno:undefined,sqlState:typeof e.sqlState==='string'&&/^[A-Z0-9]{5}$/.test(e.sqlState)?e.sqlState:undefined,syscall:code(e.syscall),
      // Only code locations, never the first line containing error messages / bound SQL.
      locations:typeof e.stack==='string'?e.stack.split('\n').filter(line=>/^\s+at .*\.(?:[cm]?js|ts):\d+:\d+\)?$/.test(line)&&!line.includes('://')).slice(0,5).map(line=>line.trim()):[]});
    current=e.cause;
  }
  return {causes};
}
export function sqlMetadata(query:unknown){
  const text=typeof query==='string'?query:'';
  const operation=text.match(/^\s*(SELECT|UPDATE|INSERT|DELETE|SET|BEGIN|COMMIT|ROLLBACK|START|SHOW)\b/i)?.[1].toUpperCase()??'OTHER';
  const table=text.match(/(?:from|update|into)\s+[`]?([a-z_][a-z_0-9]*)/i)?.[1];
  return {operation,...(table?{table}: {})};
}
export const consoleDiagnostics:DiagnosticLogger=Object.fromEntries(['info','warn','error'].map(level=>[level,(data:object,message:string)=>console.log(JSON.stringify({level,time:new Date().toISOString(),pid:process.pid,...data,message}))])) as DiagnosticLogger;

export async function diagnosticStage<T>(stage:string,work:()=>PromiseLike<T>|T):Promise<T>{
  const context=diagnosticContext.getStore();if(!context)return await work();
  const {log,...identity}=context,start=performance.now();const details={...identity,stage};
  log.info({event:'stage.started',...details},'阶段开始');
  const timer=setTimeout(()=>log.warn({event:'stage.waiting',...details,durationMs:Math.round(performance.now()-start)},'阶段仍在等待'),5000);timer.unref();
  try{const value=await work();log.info({event:'stage.completed',...details,durationMs:Math.round(performance.now()-start)},'阶段完成');return value;}
  catch(error){log.error({event:'stage.failed',...details,durationMs:Math.round(performance.now()-start),error:safeErrorDetails(error)},'阶段失败');throw error;}
  finally{clearTimeout(timer);}
}

/** Driver-supported tracing observes operations without retrying, changing queries or deadlines. */
export function installMysqlDiagnostics(fallback:DiagnosticLogger,verbose=process.env.STUDIO_DB_TRACE==='true'){
  type Context={query?:unknown;error?:unknown};
  type State={id:number;start:number;log:DiagnosticLogger;details:object;timer:NodeJS.Timeout;failed:boolean};
  const states=new WeakMap<object,State>(),timers=new Set<NodeJS.Timeout>();let sequence=0;
  const cleanups:(()=>void)[]=[];
  let queries=0,failures=0,totalMs=0,maxMs=0;
  const summary=setInterval(()=>{
    if(queries||failures)fallback.info({event:'mysql.summary',windowSeconds:30,queries,failures,totalMs,maxMs},'数据库操作汇总');
    queries=0;failures=0;totalMs=0;maxMs=0;
  },30000);summary.unref();
  for(const name of ['mysql2:query','mysql2:execute','mysql2:connect','mysql2:pool:connect']){
    const channel=tracingChannel(name);
    const subscriber={
      start(context:Context){
        const stored=diagnosticContext.getStore(),log=stored?.log??fallback,id=++sequence,start=performance.now();
        const details={databaseEvent:name,operationId:id,...(stored?.requestId?{requestId:stored.requestId}:{}),...(stored?.runId?{runId:stored.runId}:{}),...sqlMetadata(context.query)};
        const timer=setTimeout(()=>{timers.delete(timer);log.warn({event:'mysql.waiting',...details,durationMs:Math.round(performance.now()-start)},'数据库操作仍在等待');},5000);timer.unref();timers.add(timer);
        if(name==='mysql2:query'||name==='mysql2:execute')queries++;
        states.set(context,{id,start,log,details,timer,failed:false});if(verbose)log.info({event:'mysql.start',...details},'数据库操作开始');
      },
      error(context:Context){const state=states.get(context);if(!state)return;failures++;state.failed=true;clearTimeout(state.timer);timers.delete(state.timer);state.log.error({event:'mysql.failed',...state.details,durationMs:Math.round(performance.now()-state.start),error:safeErrorDetails(context.error)},'数据库操作失败');},
      asyncEnd(context:Context){const state=states.get(context);if(!state)return;clearTimeout(state.timer);timers.delete(state.timer);const durationMs=Math.round(performance.now()-state.start);if(name==='mysql2:query'||name==='mysql2:execute'){totalMs+=durationMs;maxMs=Math.max(maxMs,durationMs);}if(!state.failed&&(verbose||durationMs>=1000))state.log[durationMs>=1000?'warn':'info']({event:durationMs>=1000?'mysql.slow':'mysql.completed',...state.details,durationMs},'数据库操作完成');states.delete(context);},
    };
    channel.subscribe(subscriber);cleanups.push(()=>channel.unsubscribe(subscriber));
  }
  return()=>{clearInterval(summary);cleanups.forEach(cleanup=>cleanup());for(const timer of timers)clearTimeout(timer);timers.clear();};
}
