import { mkdir,readFile,writeFile } from 'node:fs/promises';
import { randomUUID } from 'node:crypto';
import { resolve } from 'node:path';
import { z } from 'zod';
import { eq,and } from 'drizzle-orm';
import { loadEnvironment } from './cli';
import { StudioService } from '../apps/api/service';
import { Engine } from '../apps/worker/engine';
import * as t from '../packages/database/index';
import { operationSchema,submitSchema,type RunView } from '../packages/contracts/index';

/** 调用额度仅用于测试授权边界，不参与产品计费或用量换算。 */
const approvalSchema=z.object({approvedBy:z.string().min(1),approvedAt:z.iso.datetime(),expiresAt:z.iso.datetime(),workspaceId:z.uuid(),userId:z.uuid(),maxGenerationCalls:z.number().int().min(1).max(20),costAuthorization:z.string().min(1),allowedOperations:z.array(operationSchema).min(1),cases:z.array(z.object({name:z.string().min(1),request:submitSchema})).min(1).max(20)}).strict();
const directory=resolve('output/live',new Date().toISOString().replace(/[:.]/g,'-'));
async function report(rows:unknown){await mkdir(directory,{recursive:true});await writeFile(resolve(directory,'results.json'),JSON.stringify(rows,null,2),{mode:0o600});console.log(`真实厂商测试报告：${directory}/results.json`);}
async function main(){
  const e=loadEnvironment(false),path=process.env.LIVE_APPROVAL_FILE;
  if(!e.LIVE_TEST_ENABLED||!path){await report(['LIVE-01','LIVE-02','LIVE-03'].map(id=>({id,status:'BLOCKED',reason:'未同时提供启用开关、具体厂商模型、调用次数与费用授权清单；未发起真实厂商调用。'})));process.exitCode=2;return;}
  const authorization=approvalSchema.parse(JSON.parse(await readFile(resolve(path),'utf8')));
  if(new Date(authorization.expiresAt)<=new Date())throw new Error('真实厂商测试授权已过期');
  const calls=authorization.cases.reduce((n,c)=>n+c.request.variants.length,0);
  if(calls>authorization.maxGenerationCalls)throw new Error('真实厂商测试清单超过批准调用次数');
  if(authorization.cases.some(c=>!authorization.allowedOperations.includes(c.request.operation)))throw new Error('真实厂商测试清单存在未批准模态');
  // 视频自动查单需要额外网络请求额度；此执行器仅发起明确列出的首次生成，后续状态仍保留数据库。
  const {db,pool}=t.connectDatabase(e),engine=new Engine(db,e),service=new StudioService(db);const outcomes:unknown[]=[];
  try{
    const [membership]=await db.select().from(t.memberships).where(and(eq(t.memberships.userId,authorization.userId),eq(t.memberships.workspaceId,authorization.workspaceId)));if(!membership)throw new Error('真实厂商测试授权账号不属于目标工作空间');
    const actor={userId:authorization.userId,workspaceId:authorization.workspaceId,role:membership.role,sessionId:'explicit-cli-live-authorization'};
    // 全部清单先验证，避免发现后续配置错误前已产生部分非预期付费调用。
    for(const c of authorization.cases)for(const variant of c.request.variants)await db.transaction(async tx=>{const snapshot=await service.snapshot(tx,actor,variant.deploymentId,c.request,variant.parameters,[{role:'user',content:c.request.input,attachments:c.request.attachments}]);if(snapshot.protocol==='mock')throw new Error('真实厂商测试清单不能使用 Mock');});
    for(const c of authorization.cases){const runs=await service.submit(actor,{...c.request,idempotencyKey:randomUUID(),mode:'experiment'});await Promise.all(runs.map(r=>engine.process(r.attemptId)));const actual:RunView[]=await Promise.all(runs.map(r=>service.runView(actor.workspaceId,r.id)));
      outcomes.push({name:c.name,operation:c.request.operation,status:actual.every(r=>r.status==='succeeded')?'PASS':actual.some(r=>r.status==='submitted')?'BLOCKED':'FAIL',reason:actual.some(r=>r.status==='submitted')?'视频已提交，未授权自动查单额度；记录上游任务ID且不重发生成':undefined,runs:actual});
    }
    await report({authorizedGenerationCalls:authorization.maxGenerationCalls,executedGenerationCalls:calls,outcomes,scope:'只验证所列真实模型和模态；无自动重试、无队列全局消费。'});
    if(outcomes.some(row=>(row as {status:string}).status!=='PASS'))process.exitCode=1;
  }finally{await engine.close();await pool.end();}
}
main().catch(async error=>{await report({status:'BLOCKED',reason:error instanceof Error&&/^真实厂商测试/.test(error.message)?error.message:'授权文件或配置无效；未输出私密参数。'});process.exitCode=2;});
