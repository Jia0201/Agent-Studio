import { randomUUID } from 'node:crypto';
import { and, eq, isNull } from 'drizzle-orm';
import * as t from '../database';
import { AppError } from './security';

/** 仅由明确的开发／测试迁移命令调用；登录不会自动猜测归属或提升管理员。 */
export async function migrateDefaultTenant(db:t.Database,adminUserId:string,apply=false){
  const [admin]=await db.select().from(t.users).where(and(eq(t.users.id,adminUserId),eq(t.users.disabled,false)));
  if(!admin)throw new AppError(404,'指定的默认租户管理员不存在或已停用');
  const unassigned=await db.select({id:t.workspaces.id,name:t.workspaces.name}).from(t.workspaces).where(isNull(t.workspaces.tenantId));
  const [existing]=await db.select().from(t.tenants).where(eq(t.tenants.systemKey,'default'));
  if(!apply)return {mode:'preview',tenantId:existing?.id??null,defaultWorkspaceId:existing?.defaultWorkspaceId??null,adminUserId,unassigned};
  return db.transaction(async tx=>{
    await tx.select({id:t.users.id}).from(t.users).where(eq(t.users.id,adminUserId)).for('update');
    let [tenant]=await tx.select().from(t.tenants).where(eq(t.tenants.systemKey,'default')).for('update');
    if(!tenant){
      const id=randomUUID();await tx.insert(t.tenants).values({id,name:'默认租户',systemKey:'default',createdByUserId:adminUserId});
      [tenant]=await tx.select().from(t.tenants).where(eq(t.tenants.id,id)).for('update');
    }
    if(!tenant.enabled)throw new AppError(409,'默认租户已停用，不自动重新启用');
    let defaultWorkspaceId=tenant.defaultWorkspaceId;
    let assignedDefault=false;
    if(!defaultWorkspaceId){
      // 优先保留指定管理员的旧默认空间及其数据，不复制到新空间。
      const candidates=await tx.select({id:t.workspaces.id,name:t.workspaces.name}).from(t.workspaces)
        .innerJoin(t.memberships,and(eq(t.memberships.workspaceId,t.workspaces.id),eq(t.memberships.userId,adminUserId),eq(t.memberships.role,'admin')))
        .where(isNull(t.workspaces.tenantId)).orderBy(t.workspaces.createdAt);
      defaultWorkspaceId=candidates.find(w=>['默认工作空间','默认空间'].includes(w.name))?.id??randomUUID();
      if(!candidates.some(w=>w.id===defaultWorkspaceId))await tx.insert(t.workspaces).values({id:defaultWorkspaceId,name:'默认空间',tenantId:tenant.id});
      else {
        await tx.update(t.workspaces).set({name:'默认空间',tenantId:tenant.id}).where(eq(t.workspaces.id,defaultWorkspaceId));
        await tx.update(t.sessions).set({revoked:true}).where(eq(t.sessions.workspaceId,defaultWorkspaceId));
        await tx.insert(t.tenantAuditEvents).values({id:randomUUID(),tenantId:tenant.id,userId:adminUserId,action:'tenant.workspace.default_assigned',targetId:defaultWorkspaceId,detail:{fromTenantId:null,toTenantId:tenant.id}});
        assignedDefault=true;
      }
      await tx.update(t.tenants).set({defaultWorkspaceId}).where(eq(t.tenants.id,tenant.id));
    }
    const [defaultSpace]=await tx.select().from(t.workspaces).where(and(eq(t.workspaces.id,defaultWorkspaceId),eq(t.workspaces.tenantId,tenant.id))).for('update');
    if(!defaultSpace)throw new AppError(409,'默认空间引用无效');
    const spaces=await tx.select().from(t.workspaces).where(isNull(t.workspaces.tenantId)).for('update');
    for(const space of spaces){
      await tx.update(t.workspaces).set({tenantId:tenant.id}).where(eq(t.workspaces.id,space.id));
      await tx.update(t.sessions).set({revoked:true}).where(eq(t.sessions.workspaceId,space.id));
      await tx.insert(t.tenantAuditEvents).values({id:randomUUID(),tenantId:tenant.id,userId:adminUserId,action:'tenant.workspace.default_assigned',targetId:space.id,detail:{fromTenantId:null,toTenantId:tenant.id}});
    }
    const accounts=await tx.select({user:t.users,space:t.workspaces.id}).from(t.users)
      .leftJoin(t.memberships,eq(t.memberships.userId,t.users.id)).leftJoin(t.workspaces,eq(t.workspaces.id,t.memberships.workspaceId));
    let addedMembers=0;
    for(const account of [...new Map(accounts.map(a=>[a.user.id,a.user])).values()]){
      const existingMemberships=await tx.select().from(t.tenantMemberships).where(eq(t.tenantMemberships.userId,account.id));
      const spacesForUser=await tx.select({tenantId:t.workspaces.tenantId}).from(t.memberships).innerJoin(t.workspaces,eq(t.workspaces.id,t.memberships.workspaceId)).where(eq(t.memberships.userId,account.id));
      if(account.id!==adminUserId&&existingMemberships.length&&!spacesForUser.some(s=>s.tenantId===tenant.id))continue;
      const current=existingMemberships.find(m=>m.tenantId===tenant.id);
      if(!current){await tx.insert(t.tenantMemberships).values({id:randomUUID(),tenantId:tenant.id,userId:account.id,role:account.id===adminUserId?'admin':'member',enabled:!account.disabled});addedMembers++;}
      else if(account.id===adminUserId){
        if(!current.enabled)throw new AppError(409,'指定管理员的租户成员资格已停用，请先明确恢复资格');
        if(current.role!=='admin')await tx.update(t.tenantMemberships).set({role:'admin'}).where(eq(t.tenantMemberships.id,current.id));
      }
      if(account.disabled||current?.enabled===false)continue;
      const [member]=await tx.select().from(t.memberships).where(and(eq(t.memberships.userId,account.id),eq(t.memberships.workspaceId,defaultWorkspaceId)));
      if(!member)await tx.insert(t.memberships).values({id:randomUUID(),userId:account.id,workspaceId:defaultWorkspaceId,role:account.id===adminUserId?'admin':'member'});
      else if(account.id===adminUserId&&member.role!=='admin')await tx.update(t.memberships).set({role:'admin'}).where(eq(t.memberships.id,member.id));
    }
    const assignedSpaces=spaces.length+Number(assignedDefault);
    if(!existing||assignedSpaces||addedMembers)await tx.insert(t.tenantAuditEvents).values({id:randomUUID(),tenantId:tenant.id,userId:adminUserId,action:'tenant.default.initialized',targetId:tenant.id,detail:{spaces:assignedSpaces,addedMembers,defaultWorkspaceId}});
    return {mode:'applied',tenantId:tenant.id,defaultWorkspaceId,assignedSpaces,addedMembers};
  });
}

/** 后台开通新账号时进入同一默认租户，不再每人创建一个无归属空间。 */
export async function createDefaultTenantAccount(db:t.Database,phone:string,passwordHash:string,role:'admin'|'member',options:{initialize?:boolean;tenantId?:string;actorUserId?:string}={}){
  return db.transaction(async tx=>{
    let [tenant]=await tx.select().from(t.tenants).where(options.tenantId?eq(t.tenants.id,options.tenantId):eq(t.tenants.systemKey,'default')).for('update');
    const userId=randomUUID();
    if(!tenant&&options.initialize&&!options.tenantId&&role==='admin'){
      const tenantId=randomUUID(),workspaceId=randomUUID();
      await tx.insert(t.tenants).values({id:tenantId,name:'默认租户',systemKey:'default',defaultWorkspaceId:workspaceId,createdByUserId:userId});
      await tx.insert(t.workspaces).values({id:workspaceId,name:'默认空间',tenantId});
      [tenant]=await tx.select().from(t.tenants).where(eq(t.tenants.id,tenantId));
    }
    if(!tenant?.defaultWorkspaceId)throw new AppError(409,'请先初始化默认租户和默认空间','DEFAULT_TENANT_NOT_READY');
    if(!tenant.enabled)throw new AppError(409,'租户已停用');
    if(options.actorUserId){
      const [actor]=await tx.select().from(t.tenantMemberships).innerJoin(t.users,and(eq(t.users.id,t.tenantMemberships.userId),eq(t.users.disabled,false)))
        .where(and(eq(t.tenantMemberships.tenantId,tenant.id),eq(t.tenantMemberships.userId,options.actorUserId),eq(t.tenantMemberships.role,'admin'),eq(t.tenantMemberships.enabled,true)));
      if(!actor)throw new AppError(403,'只有租户管理员可以开通本租户账号','TENANT_ADMIN_REQUIRED');
    }
    const [space]=await tx.select().from(t.workspaces).where(and(eq(t.workspaces.id,tenant.defaultWorkspaceId),eq(t.workspaces.tenantId,tenant.id)));
    if(!space)throw new AppError(409,'默认空间引用无效');
    const [existing]=await tx.select({id:t.users.id}).from(t.users).where(eq(t.users.phone,phone)).for('update');
    if(existing)throw new AppError(409,'账号已存在，不会覆盖密码');
    await tx.insert(t.users).values({id:userId,phone,passwordHash});
    await tx.insert(t.tenantMemberships).values({id:randomUUID(),tenantId:tenant.id,userId,role});
    await tx.insert(t.memberships).values({id:randomUUID(),userId,workspaceId:tenant.defaultWorkspaceId,role});
    await tx.insert(t.tenantAuditEvents).values({id:randomUUID(),tenantId:tenant.id,userId:options.actorUserId??userId,action:'tenant.account.created',targetId:userId,detail:{workspaceId:tenant.defaultWorkspaceId,role}});
    return {userId,workspaceId:tenant.defaultWorkspaceId};
  });
}
