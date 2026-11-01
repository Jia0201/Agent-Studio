import { and, eq } from 'drizzle-orm';
import type { Database } from '../database';
import * as t from '../database/schema';
import { mobileHomeSchema } from '../contracts/agent/design-documents';
import { agentApplicationHash as hash, type AgentApplicationScope } from './agent-applications';
import { assertWorkspaceExecutionAccess } from './tenant-repository';

// 初始化数据，不是前端运行时目录。已创建的版本不随代码变更被覆写。
export const mobileHomeTemplateSeeds = [
  { key: 'simple-v1', name: '简洁对话', style: 'chatgpt', title: '有什么可以帮您？', description: '从一个问题开始', questions: ['帮我整理一下思路', '帮我起草一份工作计划'] },
  { key: 'friendly-v1', name: '轻松助手', style: 'doubao', title: '你好，今天想聊些什么？', description: '工作与生活，随时问我', questions: ['一起想几个新点子', '帮我把这段话说清楚'] },
  { key: 'creative-v1', name: '灵感探索', style: 'gemini', title: '让想法更进一步', description: '探索、创作与解决问题', questions: ['帮我探索一个新方向', '比较一下不同的方案'] },
].map(seed => ({ key: seed.key, document: mobileHomeSchema.parse({ ...Object.fromEntries(Object.entries(seed).filter(([key])=>key!=='key')), kind:'mobile_home',applicationId:null,inputPlaceholder:'输入消息',showHistory:true,showAttachments:false,showVoice:false,cardVersionIds:[] }) }));

function stableId(value: unknown) { const h=hash(value);return `${h.slice(0,8)}-${h.slice(8,12)}-5${h.slice(13,16)}-a${h.slice(17,20)}-${h.slice(20,32)}`; }
export async function initializeMobileHomeTemplates(db: Database, scope: AgentApplicationScope) {
  return db.transaction(async tx=>{
    await assertWorkspaceExecutionAccess(tx,scope.userId,scope.workspaceId);
    await tx.select({id:t.users.id}).from(t.users).where(eq(t.users.id,scope.userId)).for('update');
    let created=0;
    for(const seed of mobileHomeTemplateSeeds){
      const id=stableId(['mobile-home-template',scope.workspaceId,scope.userId,seed.key]);
      const [existing]=await tx.select({id:t.agentResources.id}).from(t.agentResources).where(and(eq(t.agentResources.id,id),eq(t.agentResources.workspaceId,scope.workspaceId),eq(t.agentResources.ownerUserId,scope.userId)));
      if(existing)continue;
      const versionId=stableId([id,'published-v1']);
      const manifest={document:seed.document,publishedVersionId:versionId,builtinTemplateKey:seed.key,action:'publish'};
      await tx.insert(t.agentResources).values({id,workspaceId:scope.workspaceId,ownerUserId:scope.userId,type:'configuration',name:seed.document.name,currentRevision:1});
      await tx.insert(t.agentResourceVersions).values({id:versionId,resourceId:id,workspaceId:scope.workspaceId,ownerUserId:scope.userId,revision:1,schemaVersion:'studio-design-document/1',manifest,contentHash:hash(manifest),createdByUserId:scope.userId});
      await tx.insert(t.auditEvents).values({id:stableId([id,'audit']),workspaceId:scope.workspaceId,userId:scope.userId,action:'studio.home.template.initialized',targetId:id,detail:{templateKey:seed.key,versionId}});
      created++;
    }
    return {created};
  });
}
