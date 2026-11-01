import { randomBytes, randomUUID } from 'node:crypto';
import { and, desc, eq, inArray, isNull } from 'drizzle-orm';
import { z } from 'zod';
import { agentApiKeys, agentApplications, auditEvents, type Database } from '../database';
import type { Env } from './env';
import { AppError, equal, hmac } from './security';
import { assertWorkspaceExecutionAccess } from './tenant-repository';
import type { AgentApplicationScope } from './agent-applications';

export const createAgentApiKeySchema = z.object({ name: z.string().trim().min(1).max(80), applicationIds: z.array(z.uuid()).min(1).max(100).refine(ids=>new Set(ids).size===ids.length), expiresInDays: z.number().int().min(1).max(365) }).strict();
const own = (scope:AgentApplicationScope) => and(eq(agentApiKeys.workspaceId, scope.workspaceId), eq(agentApiKeys.ownerUserId, scope.userId));
function view(row: typeof agentApiKeys.$inferSelect) {
  return { id: row.id, name: row.name, mask: row.mask, applicationIds: row.applicationIds, expiresAt: row.expiresAt.toISOString(), revokedAt: row.revokedAt?.toISOString()??null, lastUsedAt: row.lastUsedAt?.toISOString()??null, createdAt: row.createdAt.toISOString() };
}
export function parseAgentBearer(authorization?: string) {
  const match=/^Bearer (ast_([a-f0-9-]{36})_[A-Za-z0-9_-]{43})$/i.exec(authorization??'');
  if(!match||!z.uuid().safeParse(match[2]).success)throw new AppError(401,'需要有效的 Agent API Key','INVALID_API_KEY');
  return {secret:match[1],id:match[2]};
}
export class AgentApiKeyRepository {
  constructor(private readonly db:Database,private readonly env:Env){}
  async list(scope:AgentApplicationScope){return {items:(await this.db.select().from(agentApiKeys).where(own(scope)).orderBy(desc(agentApiKeys.createdAt))).map(view)};}
  async create(scope:AgentApplicationScope,input:z.infer<typeof createAgentApiKeySchema>){
    input=createAgentApiKeySchema.parse(input);
    const id=randomUUID(),secret=`ast_${id}_${randomBytes(32).toString('base64url')}`;
    const row={id,workspaceId:scope.workspaceId,ownerUserId:scope.userId,name:input.name,secretHash:hmac(this.env.SESSION_TOKEN_PEPPER,`agent-api-key:${secret}`),mask:`ast_••••${secret.slice(-6)}`,applicationIds:input.applicationIds,expiresAt:new Date(Date.now()+input.expiresInDays*86400000),createdAt:new Date(),revokedAt:null,lastUsedAt:null};
    await this.db.transaction(async tx=>{
      await assertWorkspaceExecutionAccess(tx,scope.userId,scope.workspaceId);
      const apps=await tx.select({id:agentApplications.id}).from(agentApplications).where(and(inArray(agentApplications.id,input.applicationIds),eq(agentApplications.workspaceId,scope.workspaceId),eq(agentApplications.ownerUserId,scope.userId),isNull(agentApplications.archivedAt))).for('update');
      if(apps.length!==input.applicationIds.length)throw new AppError(404,'所选智能体不存在或无权访问','APPLICATION_NOT_FOUND');
      await tx.insert(agentApiKeys).values(row);
      await tx.insert(auditEvents).values({id:randomUUID(),workspaceId:scope.workspaceId,userId:scope.userId,action:'agent.api_key.created',targetId:id,detail:{applicationIds:input.applicationIds,expiresAt:row.expiresAt.toISOString()}});
    });
    return {...view(row),secret};
  }
  async revoke(scope:AgentApplicationScope,id:string){
    await this.db.transaction(async tx=>{
      const [row]=await tx.select().from(agentApiKeys).where(and(eq(agentApiKeys.id,id),own(scope))).for('update');
      if(!row)throw new AppError(404,'API Key 不存在');if(row.revokedAt)return;
      await tx.update(agentApiKeys).set({revokedAt:new Date()}).where(eq(agentApiKeys.id,id));
      await tx.insert(auditEvents).values({id:randomUUID(),workspaceId:scope.workspaceId,userId:scope.userId,action:'agent.api_key.revoked',targetId:id,detail:{}});
    });return {ok:true};
  }
  async authorize(authorization:string|undefined,workspaceId:string,applicationId:string){
    const {id,secret}=parseAgentBearer(authorization);
    const [row]=await this.db.select().from(agentApiKeys).where(and(eq(agentApiKeys.id,id),eq(agentApiKeys.workspaceId,workspaceId)));
    if(!row||row.revokedAt||row.expiresAt<=new Date()||!equal(row.secretHash,hmac(this.env.SESSION_TOKEN_PEPPER,`agent-api-key:${secret}`)))throw new AppError(401,'API Key 无效、已过期或已撤销','INVALID_API_KEY');
    if(!row.applicationIds.includes(applicationId))throw new AppError(403,'API Key 未授权当前智能体','API_KEY_SCOPE_DENIED');
    await assertWorkspaceExecutionAccess(this.db,row.ownerUserId,workspaceId);
    const [app]=await this.db.select({id:agentApplications.id}).from(agentApplications).where(and(eq(agentApplications.id,applicationId),eq(agentApplications.workspaceId,workspaceId),eq(agentApplications.ownerUserId,row.ownerUserId),isNull(agentApplications.archivedAt)));
    if(!app)throw new AppError(404,'智能体不存在或已归档');
    if(!row.lastUsedAt||row.lastUsedAt.getTime()<Date.now()-60000)await this.db.update(agentApiKeys).set({lastUsedAt:new Date()}).where(eq(agentApiKeys.id,id));
    return {workspaceId,userId:row.ownerUserId,tokenId:id};
  }
}
