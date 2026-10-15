import { externalAgentPath } from './agents/external';
import { randomInt, randomUUID } from 'node:crypto';
import { hash, verify, Algorithm } from '@node-rs/argon2';
import { and, eq, gt } from 'drizzle-orm';
import sharp from 'sharp';
import type { FastifyInstance, FastifyRequest } from 'fastify';
import type { Redis } from 'ioredis';
import { z } from 'zod';
import { users, sessions, memberships, workspaces, type Database } from '../../packages/database/index';
import type { Env } from '../../packages/domain/env';
import { AppError,equal,hmac,normalizePhone,token } from '../../packages/domain/security';
import { getWorkspaceContext, listWorkspaceContexts } from '../../packages/domain/tenant-repository';
import { createDefaultTenantAccount } from '../../packages/domain/tenant-defaults';
import { diagnosticStage } from '../../packages/domain/diagnostics';

export type Actor={userId:string;workspaceId:string;role:'admin'|'member';sessionId:string;tenantId?:string|null;tenantRole?:'admin'|'member'|null};
declare module 'fastify' {interface FastifyRequest {actor:Actor|null}}
export const passwordOptions={algorithm:Algorithm.Argon2id,memoryCost:19456,timeCost:2,parallelism:1};
export async function initializeAdmin(db:Database,phone:string,password:string,workspaceName='默认工作空间'){
  phone=normalizePhone(phone);if(password.length<12||password.length>128)throw new AppError(400,'初始化密码必须为 12–128 个字符');
  const passwordHash=await hash(password,passwordOptions);
  return db.transaction(async tx=>{const [existing]=await tx.select().from(users).where(eq(users.phone,phone));if(existing)throw new AppError(409,'账号已存在，初始化不会重置密码');
    const userId=randomUUID(),workspaceId=randomUUID();await tx.insert(users).values({id:userId,phone,passwordHash});await tx.insert(workspaces).values({id:workspaceId,name:workspaceName});await tx.insert(memberships).values({id:randomUUID(),workspaceId,userId,role:'admin'});return {userId,workspaceId};});
}
export async function registerAuth(app:FastifyInstance,db:Database,redis:Redis,e:Env){
  const cookie={path:'/',httpOnly:true,sameSite:'strict' as const,secure:e.APP_ENV==='production'};
  const key=(name:string)=>`${e.REDIS_KEY_PREFIX}:auth:${name}`;
  const dummyHash=await hash(token(),passwordOptions);
  const rate=async(name:string,limit:number)=>{const n=await redis.eval("local n=redis.call('INCR',KEYS[1]);if n==1 then redis.call('EXPIRE',KEYS[1],60) end;return n",1,key(name));if(Number(n)>limit)throw new AppError(429,'请求过于频繁，请稍后重试');};
  const getActor=async(request:FastifyRequest)=>{
    const value=request.cookies.studio_session;if(!value)return null;
    const [row]=await diagnosticStage('auth.session.lookup',()=>db.select({session:sessions,user:users,membership:memberships}).from(sessions).innerJoin(users,eq(sessions.userId,users.id)).innerJoin(memberships,and(eq(memberships.userId,users.id),eq(memberships.workspaceId,sessions.workspaceId))).where(and(eq(sessions.tokenHash,hmac(e.SESSION_TOKEN_PEPPER,value)),eq(sessions.revoked,false),eq(users.disabled,false),gt(sessions.expiresAt,new Date()),gt(sessions.lastSeenAt,new Date(Date.now()-30*60_000)))).limit(1));
    if(!row)return null;
    const context=await diagnosticStage('auth.workspace.access',()=>getWorkspaceContext(db,row.user.id,row.membership.workspaceId));if(!context)return null;
    // Keep authorization fresh on every request, but do not write on every list/asset fetch.
    if(Date.now()-row.session.lastSeenAt.getTime()>=60000)await diagnosticStage('auth.session.touch',()=>db.update(sessions).set({lastSeenAt:new Date()}).where(eq(sessions.id,row.session.id)));
    return {userId:row.user.id,workspaceId:row.membership.workspaceId,role:row.membership.role,sessionId:row.session.id,tenantId:context.tenantId,tenantRole:context.tenantRole};
  };
  app.decorateRequest('actor',null);
  app.addHook('onRequest',async(request,reply)=>{
    reply.header('Cache-Control','no-store');
    // 仅精确登记的内部执行端点使用逐 Run HMAC 授权；不接受浏览器会话。
    const internalPath=request.url.split('?')[0];
    // 仅这组服务接口改用每Run执行grant；每个路由仍独立验证授权及epoch。
    const internalAgent=/^\/internal\/agent-runs\/[a-f0-9-]{36}\/(?:register|events|heartbeat|finish|snapshot|checkpoints|tools\/application_context\/invoke|mcp\/[a-f0-9-]{36}\/(?:list|call))$/.test(internalPath)
      || /^\/internal\/agent-resources\/[a-f0-9-]{36}\/content$/.test(internalPath)
      || /^\/internal\/agent-memory:(?:query|cas)$/.test(internalPath)
      || /^\/internal\/skill-executions\/[a-f0-9-]{36}\/(?:claim|events|artifacts|finish)$/.test(internalPath)
      || /^\/internal\/agent-runs\/[a-f0-9-]{36}\/skills\/[a-f0-9-]{36}\/invoke$/.test(internalPath)
      || /^\/internal\/agent-skill-packages\/[a-f0-9-]{36}\/content$/.test(internalPath);
    if(!internalAgent&&!(request.method==='POST'&&externalAgentPath.test(internalPath))&&!['GET','HEAD','OPTIONS'].includes(request.method)){
      if(request.headers.origin!==e.WEB_ORIGIN||request.headers['x-studio-request']!=='1')throw new AppError(403,'跨源请求已拒绝');
    }
    if(!request.url.startsWith('/api/')||['/api/health','/api/ready','/api/auth/captcha','/api/auth/login/password'].includes(request.url.split('?')[0]))return;
    request.actor=await getActor(request);if(!request.actor)throw new AppError(401,'请登录后继续');
  });
  app.get('/api/auth/captcha',async(request,reply)=>{
    await rate('captcha:'+hmac(e.CAPTCHA_HMAC_KEY,request.ip),30);
    const previous=request.cookies.studio_challenge;if(previous)await redis.del(key('challenge:'+previous));
    const challengeId=token(),binding=request.cookies.studio_browser??token();let answer='';const alphabet='23456789ABCDEFGHJKLMNPQRSTUVWXYZ';for(let i=0;i<4;i++)answer+=alphabet[randomInt(alphabet.length)];
    if(e.APP_ENV==='test'&&e.TEST_CAPTCHA_ENABLED)answer='T3ST';
    await redis.set(key('challenge:'+challengeId),JSON.stringify({answer:hmac(e.CAPTCHA_HMAC_KEY,answer),binding:hmac(e.CAPTCHA_HMAC_KEY,binding)}),'EX',120);
    const svg=`<svg xmlns="http://www.w3.org/2000/svg" width="130" height="42"><rect width="130" height="42" fill="#f5f5f5"/>${Array.from({length:5},()=>`<path d="M${randomInt(130)} ${randomInt(42)} L${randomInt(130)} ${randomInt(42)}" stroke="#bbb"/>`).join('')}${[...answer].map((c,i)=>`<text x="${12+i*28}" y="30" font-size="25" font-family="Arial" fill="#333" transform="rotate(${randomInt(-13,14)} ${24+i*28} 22)">${c}</text>`).join('')}</svg>`;
    const png=await sharp(Buffer.from(svg)).png().toBuffer();
    reply.setCookie('studio_challenge',challengeId,{...cookie,maxAge:120}).setCookie('studio_browser',binding,{...cookie,maxAge:86400});
    return {challengeId,image:'data:image/png;base64,'+png.toString('base64'),expiresIn:120};
  });
  app.post('/api/auth/login/password',async(request,reply)=>{
    const body=z.object({phone:z.string().min(1).max(24),password:z.string().min(1).max(128),challengeId:z.string().length(64),captcha:z.string().min(1).max(8)}).parse(request.body);
    const phone=normalizePhone(body.phone);await rate('login-ip:'+hmac(e.CAPTCHA_HMAC_KEY,request.ip),20);await rate('login-account:'+hmac(e.CAPTCHA_HMAC_KEY,phone),8);
    if(body.challengeId!==request.cookies.studio_challenge)throw new AppError(400,'验证码已刷新或过期，请换一张');
    const raw=await redis.getdel(key('challenge:'+body.challengeId));reply.clearCookie('studio_challenge',cookie);
    if(!raw)throw new AppError(400,'验证码已过期或已使用，请换一张');
    const challenge=JSON.parse(raw) as {answer:string;binding:string};
    if(!equal(challenge.binding,hmac(e.CAPTCHA_HMAC_KEY,request.cookies.studio_browser??''))||!equal(challenge.answer,hmac(e.CAPTCHA_HMAC_KEY,body.captcha.trim().toUpperCase())))throw new AppError(400,'验证码错误，请换一张后重试');
    const [user]=await db.select().from(users).where(eq(users.phone,phone)).limit(1);
    const valid=await verify(user?.passwordHash??dummyHash,body.password);
    if(!valid||!user||user.disabled)throw new AppError(401,'手机号或密码错误');
    const [context]=await listWorkspaceContexts(db,user.id);if(!context)throw new AppError(403,'账号尚未分配可访问的工作空间');
    const next=token();await db.transaction(async tx=>{
      const [current]=await tx.select().from(users).where(eq(users.id,user.id)).for('update');
      if(current.disabled||current.passwordHash!==user.passwordHash)throw new AppError(401,'账号状态或密码已变更，请重新登录');
      if(!await getWorkspaceContext(tx,user.id,context.workspaceId,true))throw new AppError(403,'工作空间或租户资格已变化，请重新登录');
      if(request.cookies.studio_session)await tx.update(sessions).set({revoked:true}).where(eq(sessions.tokenHash,hmac(e.SESSION_TOKEN_PEPPER,request.cookies.studio_session)));
      await tx.insert(sessions).values({id:randomUUID(),tokenHash:hmac(e.SESSION_TOKEN_PEPPER,next),userId:user.id,workspaceId:context.workspaceId,lastSeenAt:new Date(),expiresAt:new Date(Date.now()+86400000)});
    });reply.setCookie('studio_session',next,{...cookie,maxAge:86400});return {ok:true};
  });
  app.get('/api/auth/me',async request=>{const a=request.actor!;const [workspace]=await diagnosticStage('auth.workspace.name',()=>db.select({name:workspaces.name}).from(workspaces).where(eq(workspaces.id,a.workspaceId)));return {...a,workspaceName:workspace?.name,mockEnabled:e.MOCK_PROVIDER_ENABLED,environment:e.APP_ENV};});
  app.post('/api/auth/logout',async(request,reply)=>{await db.update(sessions).set({revoked:true}).where(eq(sessions.id,request.actor!.sessionId));reply.clearCookie('studio_session',cookie);return {ok:true};});
  app.post('/api/admin/sessions/revoke',async request=>{const a=admin(request),{userId}=z.object({userId:z.uuid()}).parse(request.body);const [member]=await db.select().from(memberships).where(and(eq(memberships.userId,userId),eq(memberships.workspaceId,a.workspaceId)));if(!member)throw new AppError(404,'资源不存在');await db.update(sessions).set({revoked:true}).where(and(eq(sessions.userId,userId),eq(sessions.workspaceId,a.workspaceId)));return {ok:true};});
  app.post('/api/admin/members',async request=>{const a=request.actor!;if(a.tenantId){if(a.tenantRole!=='admin')throw new AppError(403,'此操作需要租户管理员权限');}else admin(request);const p=z.object({phone:z.string(),password:z.string().min(12).max(128),role:z.enum(['admin','member']).default('member')}).parse(request.body);const phone=normalizePhone(p.phone);if(a.tenantId){const account=await createDefaultTenantAccount(db,phone,await hash(p.password,passwordOptions),p.role,{tenantId:a.tenantId,actorUserId:a.userId});return {id:account.userId};}const userId=randomUUID();await db.transaction(async tx=>{await tx.insert(users).values({id:userId,phone,passwordHash:await hash(p.password,passwordOptions)});await tx.insert(memberships).values({id:randomUUID(),userId,workspaceId:a.workspaceId,role:p.role});});return {id:userId};});
}
export function admin(request:FastifyRequest){if(request.actor?.role!=='admin')throw new AppError(403,'此操作需要管理员权限');return request.actor;}
