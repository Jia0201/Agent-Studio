import { randomUUID } from 'node:crypto';
import type { FastifyInstance } from 'fastify';
import { and, asc, desc, eq, gt, isNull, like, lt, or, sql, type SQL } from 'drizzle-orm';
import { z } from 'zod';
import type { Database, Transaction } from '../../packages/database/index';
import { promptTemplates as templates, promptTemplateVersions as versions } from '../../packages/database/prompt-schema';
import { promptOperations, promptTemplateSchema, normalizePromptVariables, renderPrompt, type PromptTemplateUse, type PromptTemplateSnapshot } from '../../packages/contracts/prompts';
import { AppError } from '../../packages/domain/security';
import type { Actor } from './auth';

const idOf=(params:unknown)=>z.object({id:z.uuid()}).parse(params).id;
const scoped=(actor:Actor,id:string)=>and(eq(templates.workspaceId,actor.workspaceId),eq(templates.id,id));
const editable=(actor:Actor,row:typeof templates.$inferSelect)=>actor.role==='admin'||row.createdByUserId===actor.userId;
function checkedInput(body:unknown){const input=promptTemplateSchema.parse(body);try{return {...input,variables:normalizePromptVariables(input.content,input.variables)};}catch(error){throw new AppError(400,(error as Error).message);}}
// 使用明确的相关子查询别名，避免单表投影将嵌套 Column 去限定后误关联 runs.id。
const usageCount=sql<number>`(SELECT COUNT(*) FROM runs AS prompt_usage_runs WHERE prompt_usage_runs.workspace_id = prompt_templates.workspace_id AND (JSON_UNQUOTE(JSON_EXTRACT(prompt_usage_runs.snapshot, '$.promptTemplateId')) = prompt_templates.id OR JSON_UNQUOTE(JSON_EXTRACT(prompt_usage_runs.snapshot, '$.systemPromptTemplate.promptTemplateId')) = prompt_templates.id))`.mapWith(Number);

export async function freezePromptTemplate(tx:Transaction,actor:Actor,use:PromptTemplateUse|undefined,finalText:string,operation:string):Promise<PromptTemplateSnapshot|undefined>{
  if(!use)return;
  const [row]=await tx.select({template:templates,version:versions}).from(templates).innerJoin(versions,and(eq(versions.templateId,templates.id),eq(versions.workspaceId,actor.workspaceId),eq(versions.version,use.templateVersion))).where(and(scoped(actor,use.templateId),isNull(templates.deletedAt)));
  if(!row)throw new AppError(404,'提示词模板或版本不存在');
  const supported=row.version.supportedOperations;
  if(!supported.includes(operation)&&!(operation==='chat'&&supported.includes('text')))throw new AppError(400,'模板不适用于当前操作');
  try{const rendered=renderPrompt(row.version.content,row.version.variables,use.variables);return {promptTemplateId:use.templateId,promptTemplateVersion:row.version.version,promptTemplateVariables:rendered.variables,renderedPrompt:finalText};}catch(error){throw new AppError(400,(error as Error).message);}
}

export function registerPromptTemplates(app:FastifyInstance,db:Database){
  async function detail(actor:Actor,id:string){const [result]=await db.select({row:templates,usageCount}).from(templates).where(and(scoped(actor,id),isNull(templates.deletedAt)));if(!result)throw new AppError(404,'提示词模板不存在');return {...result.row,usageCount:result.usageCount,canEdit:editable(actor,result.row)};}
  app.get('/api/prompt-templates',async request=>{
    const actor=request.actor!,q=z.object({search:z.string().max(120).optional(),category:z.string().max(50).optional(),operation:z.enum(promptOperations).optional(),cursor:z.string().max(2000).optional(),limit:z.coerce.number().int().min(1).max(100).default(30),sort:z.enum(['updated','created','name']).default('updated')}).parse(request.query);
    const conditions:SQL[]=[eq(templates.workspaceId,actor.workspaceId),isNull(templates.deletedAt)];
    if(q.search){const escaped=q.search.replace(/[\\%_]/g,'\\$&');conditions.push(or(like(templates.name,`%${escaped}%`),like(templates.description,`%${escaped}%`))!);}
    if(q.category)conditions.push(eq(templates.category,q.category));if(q.operation)conditions.push(sql`JSON_CONTAINS(${templates.supportedOperations}, ${JSON.stringify(q.operation)})`);
    const column=q.sort==='name'?templates.name:q.sort==='created'?templates.createdAt:templates.updatedAt;
    if(q.cursor){try{const cursor=z.object({sort:z.literal(q.sort),value:z.string(),id:z.uuid(),filter:z.string()}).parse(JSON.parse(Buffer.from(q.cursor,'base64url').toString()));if(cursor.filter!==JSON.stringify([q.search??'',q.category??'',q.operation??'']))throw new Error();const value=q.sort==='name'?cursor.value:new Date(cursor.value);if(value instanceof Date&&!Number.isFinite(value.getTime()))throw new Error();conditions.push(or(q.sort==='name'?gt(column,value):lt(column,value),and(eq(column,value),gt(templates.id,cursor.id)))!);}catch{throw new AppError(400,'分页游标无效，请重新加载');}}
    const selected=await db.select().from(templates).where(and(...conditions)).orderBy(q.sort==='name'?asc(column):desc(column),asc(templates.id)).limit(q.limit+1);
    const rows=selected.slice(0,q.limit),last=rows.at(-1),value=last&&(q.sort==='name'?last.name:(q.sort==='created'?last.createdAt:last.updatedAt).toISOString());
    return {items:rows.map(row=>({...row,canEdit:editable(actor,row)})),nextCursor:selected.length>q.limit&&last?Buffer.from(JSON.stringify({sort:q.sort,value,id:last.id,filter:JSON.stringify([q.search??'',q.category??'',q.operation??''])})).toString('base64url'):null};
  });
  app.post('/api/prompt-templates',async request=>{const actor=request.actor!,input=checkedInput(request.body),id=randomUUID();await db.transaction(async tx=>{await tx.insert(templates).values({...input,id,workspaceId:actor.workspaceId,createdByUserId:actor.userId});await tx.insert(versions).values({...input,id:randomUUID(),templateId:id,workspaceId:actor.workspaceId,version:1,createdByUserId:actor.userId});});return detail(actor,id);});
  app.get('/api/prompt-templates/:id',request=>detail(request.actor!,idOf(request.params)));
  app.patch('/api/prompt-templates/:id',async request=>{const actor=request.actor!,id=idOf(request.params),{expectedVersion,...body}=z.object({expectedVersion:z.number().int().positive()}).passthrough().parse(request.body);await db.transaction(async tx=>{const [old]=await tx.select().from(templates).where(and(scoped(actor,id),isNull(templates.deletedAt))).for('update');if(!old)throw new AppError(404,'提示词模板不存在');if(!editable(actor,old))throw new AppError(403,'仅创建者或管理员可修改模板');if(old.currentVersion!==expectedVersion)throw new AppError(409,'模板已被其他页面修改，请重新加载后保存');const input=checkedInput({...Object.fromEntries(Object.keys(promptTemplateSchema.shape).map(key=>[key,old[key as keyof typeof old]])),...body}),version=old.currentVersion+1;await tx.update(templates).set({...input,currentVersion:version,updatedAt:new Date()}).where(scoped(actor,id));await tx.insert(versions).values({...input,id:randomUUID(),templateId:id,workspaceId:actor.workspaceId,version,createdByUserId:actor.userId});});return detail(actor,id);});
  app.delete('/api/prompt-templates/:id',async request=>{const actor=request.actor!,id=idOf(request.params);await db.transaction(async tx=>{const [old]=await tx.select().from(templates).where(and(scoped(actor,id),isNull(templates.deletedAt))).for('update');if(!old)throw new AppError(404,'提示词模板不存在');if(!editable(actor,old))throw new AppError(403,'仅创建者或管理员可删除模板');await tx.update(templates).set({deletedAt:new Date(),updatedAt:new Date()}).where(scoped(actor,id));});return {ok:true};});
  app.get('/api/prompt-templates/:id/versions',async request=>{const actor=request.actor!,id=idOf(request.params);const [exists]=await db.select({id:templates.id}).from(templates).where(scoped(actor,id));if(!exists)throw new AppError(404,'提示词模板不存在');return {items:await db.select().from(versions).where(and(eq(versions.workspaceId,actor.workspaceId),eq(versions.templateId,id))).orderBy(desc(versions.version))};});
}
