import {randomBytes,randomUUID} from 'node:crypto';
import {mkdir,writeFile} from 'node:fs/promises';
import {it,expect} from 'vitest';
import {eq} from 'drizzle-orm';
import {loadEnvironment} from '../../scripts/cli';
import {createApp} from '../../apps/api/server';
import {connectDatabase,users,workspaces,memberships,sessions} from '../../packages/database';
import {hmac} from '../../packages/domain/security';

it('真实已登录基础读取：串行、并发、空闲后重连，不调用模型',async()=>{
  const env={...loadEnvironment(true),MYSQL_CONNECTION_LIMIT:1,MYSQL_API_CONNECTION_LIMIT:2};
  const {db,pool}=connectDatabase(env),workspaceId=randomUUID(),userId=randomUUID(),secret=randomBytes(32).toString('hex');
  let app:Awaited<ReturnType<typeof createApp>>['app']|undefined;
  const samples:{path:string;status:number;milliseconds:number;phase:string}[]=[];
  try{
    await db.insert(workspaces).values({id:workspaceId,name:'只读性能回归临时空间'});
    await db.insert(users).values({id:userId,phone:`read-${userId.slice(0,12)}`,passwordHash:'not-a-login-hash'});
    await db.insert(memberships).values({id:randomUUID(),workspaceId,userId,role:'member'});
    await db.insert(sessions).values({id:randomUUID(),workspaceId,userId,tokenHash:hmac(env.SESSION_TOKEN_PEPPER,secret),lastSeenAt:new Date(),expiresAt:new Date(Date.now()+3600000)});
    let url=process.env.STUDIO_READ_TEST_URL;
    if(!url){app=(await createApp(env)).app;url=await app.listen({port:0,host:'127.0.0.1'});}
    const read=async(path:string,phase:string)=>{
      const start=performance.now(),response=await fetch(url+path,{headers:{cookie:`studio_session=${secret}`},signal:AbortSignal.timeout(15000)});
      const body=await response.json(),milliseconds=Math.round(performance.now()-start);samples.push({path,status:response.status,milliseconds,phase});
      expect(response.status).toBe(200);if(path==='/api/auth/me')expect(body.userId).toBe(userId);
      expect(milliseconds).toBeLessThan(10000);
    };
    for(const path of ['/api/auth/me','/api/provider-catalog','/api/deployments','/api/studio/overview'])await read(path,'serial');
    await Promise.all(Array.from({length:4},()=>read('/api/auth/me','concurrent')));
    await new Promise(resolve=>setTimeout(resolve,35000));
    await read('/api/auth/me','after-idle-35s');
  }finally{
    await mkdir('output/diagnostics',{recursive:true});
    await writeFile('output/diagnostics/read-performance.json',JSON.stringify({at:new Date().toISOString(),live:false,samples},null,2));
    console.log('READ_PATH_PERFORMANCE',JSON.stringify(samples));
    await app?.close();
    await db.delete(sessions).where(eq(sessions.userId,userId));await db.delete(memberships).where(eq(memberships.userId,userId));
    await db.delete(users).where(eq(users.id,userId));await db.delete(workspaces).where(eq(workspaces.id,workspaceId));await pool.end();
  }
},90000);
