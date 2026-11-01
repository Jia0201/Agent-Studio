import { and, eq, isNull } from 'drizzle-orm';
import type { Database } from '../database';
import * as t from '../database/schema';
import { resultCardSchema } from '../contracts/agent/design-documents';
import { detectExperienceCards, type ExperienceCardPresentation } from '../contracts/agent/experience-cards';
import { agentApplicationHash as hash, type AgentApplicationScope } from './agent-applications';
import { assertWorkspaceExecutionAccess } from './tenant-repository';
import { AppError } from './security';

// 智能体验按返回的 cardId 解析，不要求首页或智能体预先绑定卡片。
// 首次渲染固定样式版本，后续重读不会随卡片发布改变旧对话。
export async function resolveExperienceCards(db:Database,scope:AgentApplicationScope,runId:string){
  return db.transaction(async tx=>{
    await assertWorkspaceExecutionAccess(tx,scope.userId,scope.workspaceId);
    await tx.select({id:t.users.id}).from(t.users).where(eq(t.users.id,scope.userId)).for('update');
    const [run]=await tx.select({id:t.agentRuns.id}).from(t.agentRuns).where(and(eq(t.agentRuns.id,runId),eq(t.agentRuns.workspaceId,scope.workspaceId),eq(t.agentRuns.ownerUserId,scope.userId)));
    if(!run)throw new AppError(404,'运行不存在或无权访问','NOT_FOUND');
    const key=hash(['experience-cards',scope.workspaceId,scope.userId,runId]),id=`${key.slice(0,8)}-${key.slice(8,12)}-5${key.slice(13,16)}-a${key.slice(17,20)}-${key.slice(20,32)}`;
    const [saved]=await tx.select().from(t.agentResourceVersions).where(and(eq(t.agentResourceVersions.resourceId,id),eq(t.agentResourceVersions.workspaceId,scope.workspaceId),eq(t.agentResourceVersions.ownerUserId,scope.userId)));
    if(saved){if(hash(saved.manifest)!==saved.contentHash)throw new AppError(409,'卡片渲染记录校验失败','CONTENT_HASH_MISMATCH');return {items:saved.manifest.items as unknown as ExperienceCardPresentation[],missing:saved.manifest.missing as unknown as string[]};}
    const [event]=await tx.select().from(t.agentEvents).where(and(eq(t.agentEvents.runId,runId),eq(t.agentEvents.workspaceId,scope.workspaceId),eq(t.agentEvents.ownerUserId,scope.userId),eq(t.agentEvents.sourceId,'control-plane'),eq(t.agentEvents.sourceEventId,'finish')));
    const result=event?.payload.result as {text?:unknown}|undefined;
    if(typeof result?.text!=='string')throw new AppError(409,'正在等待完整的智能体回复','CARD_RESULT_PENDING');
    const cards=detectExperienceCards(result.text),items:ExperienceCardPresentation[]=[],missing:string[]=[];
    const current=await tx.select({resource:t.agentResources,version:t.agentResourceVersions}).from(t.agentResources).innerJoin(t.agentResourceVersions,and(eq(t.agentResources.id,t.agentResourceVersions.resourceId),eq(t.agentResources.currentRevision,t.agentResourceVersions.revision))).where(and(eq(t.agentResources.workspaceId,scope.workspaceId),eq(t.agentResources.ownerUserId,scope.userId),eq(t.agentResourceVersions.workspaceId,scope.workspaceId),eq(t.agentResourceVersions.ownerUserId,scope.userId),isNull(t.agentResources.archivedAt),eq(t.agentResourceVersions.schemaVersion,'studio-design-document/1')));
    const published=new Map<string,{versionId:string;document:ReturnType<typeof resultCardSchema.parse>}>();
    for(const row of current){
      if(hash(row.version.manifest)!==row.version.contentHash)throw new AppError(409,'配置版本内容校验失败','CONTENT_HASH_MISMATCH');
      const versionId=row.version.manifest.publishedVersionId;
      if(typeof versionId!=='string'||!resultCardSchema.safeParse(row.version.manifest.document).success)continue;
      const [version]=await tx.select().from(t.agentResourceVersions).where(and(eq(t.agentResourceVersions.id,versionId),eq(t.agentResourceVersions.resourceId,row.resource.id),eq(t.agentResourceVersions.workspaceId,scope.workspaceId),eq(t.agentResourceVersions.ownerUserId,scope.userId)));
      if(!version||hash(version.manifest)!==version.contentHash)throw new AppError(409,'卡片版本内容校验失败','CONTENT_HASH_MISMATCH');
      const parsed=resultCardSchema.safeParse(version.manifest.document);if(parsed.success)published.set(parsed.data.cardId??row.resource.id,{versionId,document:{...parsed.data,sampleData:{}}});
    }
    for(const card of cards){const style=published.get(card.cardId);if(style)items.push({...card,...style});else missing.push(card.cardId);}
    // 未发布的卡片稍后可补齐；没有样式时不写一个永久空快照。
    if(items.length&&missing.length===0){
      const manifest=JSON.parse(JSON.stringify({runId,items,missing}));
      await tx.insert(t.agentResources).values({id,workspaceId:scope.workspaceId,ownerUserId:scope.userId,type:'configuration',name:'智能体验卡片呈现',currentRevision:1});
      await tx.insert(t.agentResourceVersions).values({id,resourceId:id,workspaceId:scope.workspaceId,ownerUserId:scope.userId,revision:1,schemaVersion:'experience-card-presentation/1',manifest,contentHash:hash(manifest),createdByUserId:scope.userId});
    }
    return {items,missing};
  });
}
