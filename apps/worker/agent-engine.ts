import { and, asc, eq, isNull, lte, sql } from 'drizzle-orm';
import { Queue, Worker } from 'bullmq';
import { Redis } from 'ioredis';
import * as t from '../../packages/database/index';
import { redisOptions, type Env } from '../../packages/domain/env';
import { createAgentExecutionGrant } from '../../packages/domain/agent-runtime-auth';
import { DrizzleAgentExecutionRepository } from '../../packages/domain/agent-execution-repository';
import {consoleDiagnostics as log,diagnosticContext,safeErrorDetails} from '../../packages/domain/diagnostics';
import {WakeupLoop,subscribeWorkerWakeups} from '../../packages/domain/worker-wakeup';

/** 只负责可靠交接；推理/工具循环属于 Python AgentScope。 */
export class AgentEngine {
  private readonly repository: DrizzleAgentExecutionRepository;
  private queue?: Queue;
  private worker?: Worker;
  private loop?: WakeupLoop;
  private stopNotifications?:()=>void;
  private tickPromise?: Promise<void>;
  private closing = false;
  private notifications?: Redis;

  constructor(private readonly db: t.Database, private readonly env: Env) {
    this.repository = new DrizzleAgentExecutionRepository(db, env);
  }

  async start() {
    if (!this.env.AGENT_RUNTIME_ENABLED) return;
    const connection = { ...redisOptions(this.env), maxRetriesPerRequest: null };
    this.notifications=new Redis({...redisOptions(this.env),maxRetriesPerRequest:1});
    this.notifications.on('error',error=>log.error({event:'agent.notifications.error',error:safeErrorDetails(error)},'Agent 发布通知连接错误'));
    this.queue = new Queue('agent-runs', { connection, prefix: this.env.REDIS_KEY_PREFIX });
    this.queue.on('error',error=>log.error({event:'agent.queue.error',error:safeErrorDetails(error)},'Agent 队列错误'));
    this.worker = new Worker('agent-runs', async job => {
      if (typeof job.data?.runId !== 'string') throw new Error('Agent 任务标识无效');
      await diagnosticContext.run({runId:job.data.runId,log},()=>this.process(job.data.runId));
    }, { connection, prefix: this.env.REDIS_KEY_PREFIX, concurrency: 4 });
    this.worker.on('error',error=>log.error({event:'agent.worker.error',error:safeErrorDetails(error)},'Agent Worker 错误'));
    this.worker.on('active',job=>log.info({event:'agent.job.active',jobId:job.id,runId:job.data.runId},'Agent 任务开始交接'));
    this.worker.on('completed',job=>log.info({event:'agent.job.completed',jobId:job.id,runId:job.data.runId},'Agent 队列任务处理结束，执行结果以 Run 状态为准'));
    this.worker.on('failed', (job,error) => {
      log.error({event:'agent.job.failed',jobId:job?.id,runId:job?.data.runId,error:safeErrorDetails(error)},'Agent 任务交接失败');
      if (job && job.attemptsMade >= (job.opts.attempts ?? 1)) {
        // 仅尚未claim的排队任务可以失败；未知提交绝不重新生成。
        void this.repository.markDispatchUnavailable(job.data.runId).catch(error=>log.error({event:'agent.dispatch.persist_failed',runId:job.data.runId,error:safeErrorDetails(error)},'Agent 失败状态保存失败'));
      }
    });
    this.loop=new WakeupLoop(()=>this.tick(),error=>log.error({event:'agent.tick.failed',error:safeErrorDetails(error)},'Agent 队列补偿失败'));
    this.stopNotifications=await subscribeWorkerWakeups(this.env,this.loop);
    await this.loop.start();
  }

  async process(runId: string) {
    // 不可执行的服务不能消费/claim任务，恢复配置后仍可安全投递。
    const ready = await fetch(new URL('/health/ready', this.env.AGENT_RUNTIME_URL), {
      signal: AbortSignal.timeout(5000), redirect: 'error',
    });
    if (!ready.ok) throw new Error('AgentScope 执行服务尚未就绪');
    const start = await this.repository.claim(runId);
    if (!start) return;
    const grant = createAgentExecutionGrant(this.env.AGENT_CONTROL_PLANE_KEY!, start.runId, start.leaseEpoch, start.runtimeExecutionKey);
    try {
      const response = await fetch(new URL('/internal/runtime/executions', this.env.AGENT_RUNTIME_URL), {
        method: 'POST', redirect: 'error', signal: AbortSignal.timeout(15_000),
        headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${this.env.AGENT_RUNTIME_AUTH_KEY}`, 'X-Agent-Control-Token': grant },
        body: JSON.stringify(start),
      });
      if (response.status !== 202) {
        const body=await response.json().catch(()=>null) as {detail?:{code?:string;accepted?:boolean;runId?:string;runtimeExecutionKey?:string}}|null;
        const detail=body?.detail;
        if(response.status===409&&detail?.code==='RUNTIME_IMAGE_MISMATCH'&&detail.accepted===false&&detail.runId===start.runId&&detail.runtimeExecutionKey===start.runtimeExecutionKey){
          log.warn({event:'agent.dispatch.rejected',runId,httpStatus:response.status,code:detail.code,expectedDigest:start.expectedRuntimeImageDigest},'AgentScope 在执行前拒绝请求');
          await this.repository.markDispatchRejected(runId,start.leaseEpoch);
          return;
        }
        // Do not log arbitrary upstream bodies: they may contain credentials/prompts.
        log.warn({event:'agent.dispatch.http_error',runId,httpStatus:response.status},'AgentScope 未确认交接，请核对运行记录');
        throw new Error('AgentScope 执行交接未确认');
      }
      const accepted = await response.json() as { runtimeExecutionKey?: string };
      if (accepted.runtimeExecutionKey !== start.runtimeExecutionKey) throw new Error('AgentScope 执行身份不一致');
    } catch (error) {
      log.error({event:'agent.dispatch.unknown',runId,error:safeErrorDetails(error)},'AgentScope 交接结果未知，不重放请求');
      // 接口超时可能已启动模型。只记录未知，不重复调用生成。
      await this.repository.markDispatchUnknown(runId, start.leaseEpoch);
    }
  }

  tick(): Promise<void> {
    if (this.closing || !this.queue) return Promise.resolve();
    if (this.tickPromise) return this.tickPromise;
    this.tickPromise = this.deliver().finally(() => { this.tickPromise = undefined; });
    return this.tickPromise;
  }

  private async deliver() {
    const pending = await this.db.select().from(t.agentOutbox)
      .where(and(isNull(t.agentOutbox.deliveredAt), lte(t.agentOutbox.availableAt, new Date()),
        sql`JSON_UNQUOTE(JSON_EXTRACT(${t.agentOutbox.payload}, '$.queueNamespace')) = ${this.env.REDIS_KEY_PREFIX}`,
        sql`JSON_UNQUOTE(JSON_EXTRACT(${t.agentOutbox.payload}, '$.environment')) = ${this.env.APP_ENV}`))
      .orderBy(asc(t.agentOutbox.createdAt)).limit(20);
    for (const item of pending) {
      try {
        if(item.kind==='configuration.published'){
          // Notification is advisory: every new turn still reads MySQL.
          await this.notifications!.publish(`${this.env.REDIS_KEY_PREFIX}:agent-configuration`,JSON.stringify({workspaceId:item.workspaceId,...item.payload}));
        }else if(item.kind==='dispatch'&&item.runId){await this.queue!.add('execute', { runId: item.runId }, {
          jobId: item.id, attempts: 5, backoff: { type: 'exponential', delay: 2000 },
          removeOnComplete: 200, removeOnFail: 200,
        });}else throw new Error('UNKNOWN_OUTBOX_KIND');
        await this.db.update(t.agentOutbox).set({ deliveredAt: new Date(), lastError: null }).where(eq(t.agentOutbox.id, item.id));
      } catch (error) {
        log.error({event:'agent.outbox.failed',outboxId:item.id,runId:item.runId,error:safeErrorDetails(error)},'Agent 发件箱投递失败');
        await this.db.update(t.agentOutbox).set({ retryCount: item.retryCount + 1, lastError: 'AGENT_QUEUE_UNAVAILABLE', availableAt: new Date(Date.now() + 5000) }).where(eq(t.agentOutbox.id, item.id));
      }
    }
    if(pending.length===20)this.loop?.wake();
    await this.repository.reconcileExpired();
  }

  async close() {
    this.closing = true;
    this.stopNotifications?.();
    await this.loop?.close();
    await this.tickPromise;
    await this.worker?.close();
    await this.queue?.close();
    this.notifications?.disconnect();
  }
}
