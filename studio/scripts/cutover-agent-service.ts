import {and,eq,isNull,inArray} from 'drizzle-orm';
import * as t from '../packages/database';
import type {Env} from '../packages/domain/env';
import {DrizzleAgentReleaseRepository} from '../packages/domain/agent-release-repository';
import {agentApplicationHash} from '../packages/domain/agent-applications';
import {z} from 'zod';

/** Explicit startup flag only; never perform inference or replay old tasks. */
export async function cutoverAgentService(env:Env,applicationIds:string[]){
  z.array(z.uuid()).min(1).parse(applicationIds);
  const {db,pool}=t.connectDatabase(env);
  try{
    const active=await db.select({id:t.agentRuns.id,payload:t.agentOutbox.payload}).from(t.agentRuns).innerJoin(t.agentOutbox,and(eq(t.agentOutbox.runId,t.agentRuns.id),eq(t.agentOutbox.kind,'dispatch'))).where(inArray(t.agentRuns.status,['queued','dispatching','running','waiting_input','waiting_tool_confirmation','cancel_requested']));
    if(active.some(run=>run.payload.queueNamespace===env.REDIS_KEY_PREFIX&&run.payload.environment===env.APP_ENV))throw new Error('CUTOVER_REQUIRES_DRAINED_RUNS');
    const pointers=await db.select({resource:t.agentResources,version:t.agentResourceVersions}).from(t.agentResources).innerJoin(t.agentResourceVersions,and(eq(t.agentResourceVersions.resourceId,t.agentResources.id),eq(t.agentResourceVersions.revision,t.agentResources.currentRevision))).where(and(eq(t.agentResources.type,'configuration'),isNull(t.agentResources.archivedAt)));
    const repository=new DrizzleAgentReleaseRepository(db,env),results:{applicationId:string;status:string}[]=[];
    for(const pointer of pointers){
      const manifest=pointer.version.manifest;
      if(manifest.kind!=='agent-deployment'||typeof manifest.releaseId!=='string'||typeof manifest.applicationId!=='string')continue;
      if(!applicationIds.includes(manifest.applicationId))continue;
      try{
        await repository.deploy({workspaceId:pointer.resource.workspaceId,userId:pointer.resource.ownerUserId},manifest.releaseId,pointer.resource.currentRevision,`cutover:${agentApplicationHash([pointer.resource.id,env.AGENT_RUNTIME_IMAGE_DIGEST])}`);
        results.push({applicationId:manifest.applicationId,status:'configuration_loaded'});
      }catch{results.push({applicationId:manifest.applicationId,status:'blocked_previous_pointer_retained'});}
    }
    for(const id of applicationIds)if(!results.some(result=>result.applicationId===id))results.push({applicationId:id,status:'no_current_publication'});
    console.log(JSON.stringify({officialServiceCutover:results,modelCalls:0,oldRunsReplayed:0}));
    return results;
  }finally{await pool.end();}
}
