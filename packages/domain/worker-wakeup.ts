import {Redis} from 'ioredis';
import {redisOptions,type Env} from './env';
import {consoleDiagnostics,safeErrorDetails} from './diagnostics';

/** One scan at a time. Notifications are hints; persisted outbox remains authoritative. */
export class WakeupLoop {
  private timer?:NodeJS.Timeout;
  private dueAt=Infinity;
  private running?:Promise<void>;
  private pending=false;
  private closed=false;
  constructor(private work:()=>Promise<void>,private onError:(error:unknown)=>void,private intervalMs=30000){}
  start(){return this.run();}
  wake(){if(this.closed)return;this.pending=true;if(!this.running)this.schedule(250);}
  private schedule(delay:number){
    const dueAt=Date.now()+delay;if(this.timer&&this.dueAt<=dueAt)return;
    clearTimeout(this.timer);this.dueAt=dueAt;this.timer=setTimeout(()=>void this.run(),delay);this.timer.unref();
  }
  private run():Promise<void>{
    if(this.closed)return Promise.resolve();if(this.running)return this.running;
    clearTimeout(this.timer);this.timer=undefined;this.dueAt=Infinity;this.pending=false;
    this.running=Promise.resolve().then(this.work).catch(this.onError).finally(()=>{
      this.running=undefined;if(!this.closed)this.schedule(this.pending?250:this.intervalMs);
    });return this.running;
  }
  async close(){this.closed=true;clearTimeout(this.timer);await this.running;}
}

export const workerWakeChannel=(env:Env)=>`${env.REDIS_KEY_PREFIX}:worker-wakeup`;
export async function notifyWorker(redis:Pick<Redis,'publish'>,env:Env){
  try{await redis.publish(workerWakeChannel(env),'wake');}
  catch(error){consoleDiagnostics.warn({event:'worker.notify.failed',error:safeErrorDetails(error)},'通知不可用，将由低频补偿读取持久化任务');}
}
export async function subscribeWorkerWakeups(env:Env,loop:WakeupLoop){
  const subscriber=new Redis({...redisOptions(env),enableOfflineQueue:true});
  subscriber.on('error',error=>consoleDiagnostics.warn({event:'worker.subscription.failed',error:safeErrorDetails(error)},'Worker 通知连接异常，保留低频补偿'));
  subscriber.on('message',()=>loop.wake());
  // Reconnect may have missed messages. Wake once after resubscription becomes possible.
  subscriber.on('ready',()=>loop.wake());
  try{await subscriber.subscribe(workerWakeChannel(env));}catch(error){consoleDiagnostics.warn({event:'worker.subscription.unavailable',error:safeErrorDetails(error)},'暂未订阅通知，保留低频补偿');}
  return()=>subscriber.disconnect();
}
