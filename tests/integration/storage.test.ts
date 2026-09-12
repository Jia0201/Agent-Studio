import { afterAll, beforeAll, describe, expect, test } from 'vitest';
import { randomUUID } from 'node:crypto';
import { Readable } from 'node:stream';
import sharp from 'sharp';
import { and,eq,isNull } from 'drizzle-orm';
import { createApp } from '../../apps/api/server';
import { initializeAdmin } from '../../apps/api/auth';
import { loadEnvironment,testPassword,testPhone } from '../../scripts/cli';
import { AssetStore,type AssetOwner } from '../../packages/domain/assets';
import { MinioStorage,objectKey,storageDate,type StorageService } from '../../packages/domain/storage';
import { AppError,sha256 } from '../../packages/domain/security';
import { validateUrl } from '../../packages/model-executor/network';
import * as t from '../../packages/database/index';
import { png,wav,mp4 } from '../fixtures/media';

describe('MinIO 真实对象与账号/业务会话隔离（用户批准的本轮test前缀）',()=>{
  const env=loadEnvironment(true);let system:Awaited<ReturnType<typeof createApp>>,store:AssetStore,account:Awaited<ReturnType<typeof initializeAdmin>>,other:Awaited<ReturnType<typeof initializeAdmin>>;
  let sessionId:string,otherSessionId:string,cookieA='',cookieB='',cookieMember='',memberId:string;
  let imageId:string,videoId:string;
  const createdIds=new Set<string>();
  const access=()=>({accountId:account.userId,workspaceId:account.workspaceId});
  const owner=(source:AssetOwner['source']='upload'):AssetOwner=>({...access(),sessionId,source});
  async function call(method:'GET'|'POST'|'DELETE',url:string,body?:unknown,cookie=cookieA,headers:Record<string,string>={}){return system.app.inject({method,url,payload:body as Record<string,unknown>|undefined,headers:{origin:env.WEB_ORIGIN,'x-studio-request':'1',cookie,...headers}});}
  async function login(phone:string,password:string){const challenge=await system.app.inject({url:'/api/auth/captcha'}),cookies=challenge.cookies.map(c=>`${c.name}=${c.value}`).join('; '),response=await call('POST','/api/auth/login/password',{phone,password,challengeId:challenge.json().challengeId,captcha:'T3ST'},cookies);expect(response.statusCode).toBe(200);return response.cookies.map(c=>`${c.name}=${c.value}`).join('; ');}
  async function upload(bytes:Buffer,mime:string,name:string,cookie=cookieA,sid=sessionId){const boundary=`studio-${randomUUID()}`;const body=Buffer.concat([Buffer.from(`--${boundary}\r\nContent-Disposition: form-data; name="file"; filename="${name}"\r\nContent-Type: ${mime}\r\n\r\n`),bytes,Buffer.from(`\r\n--${boundary}--\r\n`)]);return system.app.inject({method:'POST',url:`/api/artifacts?sessionId=${sid}`,payload:body,headers:{origin:env.WEB_ORIGIN,'x-studio-request':'1',cookie,'content-type':`multipart/form-data; boundary=${boundary}`}});}
  async function save(bytes:Buffer,mime:string,name:string){const r=await upload(bytes,mime,name);expect(r.statusCode).toBe(200);createdIds.add(r.json().id);return r.json<{id:string;status:string;sha256:string;size:number}>();}
  beforeAll(async()=>{
    await t.migrateDatabase(env);system=await createApp(env);store=new AssetStore(system.db,env);await store.storage.ready();
    const p=testPhone(),pw=testPassword(),b=testPhone(),bp=testPassword();account=await initializeAdmin(system.db,p,pw,`存储 A ${randomUUID()}`);other=await initializeAdmin(system.db,b,bp,`存储 B ${randomUUID()}`);cookieA=await login(p,pw);cookieB=await login(b,bp);
    sessionId=(await call('POST','/api/asset-sessions',{kind:'experiment'})).json().id;otherSessionId=(await call('POST','/api/asset-sessions',{kind:'experiment'},cookieB)).json().id;
    const m=testPhone(),mp=testPassword();const member=await call('POST','/api/admin/members',{phone:m,password:mp,role:'member'});expect(member.statusCode).toBe(200);memberId=member.json().id;cookieMember=await login(m,mp);
  },120000);
  afterAll(async()=>{
    // 只枚举本轮新账号已有明确数据库记录的对象；无桶扫描、无批量删除、无旧数据操作。
    if(system&&account){const rows=await system.db.select().from(t.artifacts).where(and(eq(t.artifacts.accountId,account.userId),eq(t.artifacts.storageBackend,'minio'),isNull(t.artifacts.deletedAt)));for(const row of rows){createdIds.add(row.id);await store.delete(access(),row.id);}}
    if(system&&other){const rows=await system.db.select().from(t.artifacts).where(and(eq(t.artifacts.accountId,other.userId),eq(t.artifacts.storageBackend,'minio'),isNull(t.artifacts.deletedAt)));for(const row of rows)await store.delete({accountId:other.userId,workspaceId:other.workspaceId},row.id);}
    store?.storage.close();await system?.app.close();
  },120000);
  test('[STO-01] 图片和视频对象key、桶、owner、业务session和元数据落库',async()=>{
    imageId=(await save(png,'image/png','输入图片.png')).id;videoId=(await save(mp4,'video/mp4','结果视频.mp4')).id;
    for(const [id,category,ext] of [[imageId,'images','png'],[videoId,'videos','mp4']]){const row=await store.record(access(),id);expect(row).toMatchObject({accountId:account.userId,workspaceId:account.workspaceId,sessionId,bucket:'studio',storageBackend:'minio',status:'ready',category,storageDate:storageDate()});expect(row.objectKey).toBe(`test/accounts/${account.userId}/sessions/${sessionId}/${row.storageDate}/${category}/${id}.${ext}`);expect(row.sha256).toMatch(/^[a-f0-9]{64}$/);expect(row.size).toBeGreaterThan(0);}
    for(const [id,bytes,mime] of [[imageId,png,'image/png'],[videoId,mp4,'video/mp4']] as const){const row=await store.record(access(),id);expect(row.size).toBe(bytes.length);expect(row.sha256).toBe(sha256(bytes));expect(await store.storage.head(row.objectKey!)).toMatchObject({size:bytes.length,mime});}
  });
  test('[STO-02] 相同文件名生成不同assetId和对象key，不覆盖已有内容',async()=>{
    const different=await sharp(png).resize(7,9).png().toBuffer();expect(different).not.toEqual(png);const a=await save(png,'image/png','相同名字.png'),b=await save(different,'image/png','相同名字.png');expect(a.id).not.toBe(b.id);const ar=await store.record(access(),a.id),br=await store.record(access(),b.id);expect(ar.objectKey).not.toBe(br.objectKey);expect(sha256((await store.get(access(),a.id)).bytes)).toBe(sha256(png));expect(sha256((await store.get(access(),b.id)).bytes)).toBe(sha256(different));
  });
  test('[STO-03][ASSET-04] 账号A不能列出读取删除B资产，同工作空间成员亦拒绝',async()=>{
    const b=await upload(png,'image/png','账号B.png',cookieB,otherSessionId);expect(b.statusCode).toBe(200);const bId=b.json().id;
    for(const url of [`/api/artifacts/${bId}`,`/api/asset-sessions/${otherSessionId}/assets`])expect((await call('GET',url)).statusCode).toBe(404);expect((await call('DELETE',`/api/artifacts/${bId}`,{})).statusCode).toBe(404);
    for(const url of [`/api/artifacts/${imageId}`,`/api/asset-sessions/${sessionId}/assets`])expect((await call('GET',url,undefined,cookieMember)).statusCode).toBe(404);expect((await call('DELETE',`/api/artifacts/${imageId}`,{},cookieMember)).statusCode).toBe(404);
    expect(memberId).not.toBe(account.userId);
  });
  test('[STO-04] 篡改session、日期、对象key、assetId均不能扩大访问范围',async()=>{
    expect((await upload(png,'image/png','篡改.png',cookieA,otherSessionId)).statusCode).toBe(404);
    expect((await call('GET',`/api/asset-sessions/${sessionId}/assets?date=1999-01-01`)).json()).toEqual([]);
    expect((await call('GET',`/api/artifacts/${imageId}?key=prod/accounts/elsewhere`)).statusCode).toBe(400);
    expect((await call('GET',`/api/artifacts/${randomUUID()}`)).statusCode).toBe(404);
    expect((await call('GET',`/api/asset-sessions/${sessionId}/assets?date=..%2F..`)).statusCode).toBe(400);
  });
  test('[STO-05] 未登录匿名上传、列表和读取链接均拒绝',async()=>{
    expect((await call('GET',`/api/artifacts/${imageId}`,undefined,'')).statusCode).toBe(401);expect((await call('GET',`/api/asset-sessions/${sessionId}/assets`,undefined,'')).statusCode).toBe(401);expect((await upload(png,'image/png','匿名.png','')).statusCode).toBe(401);
  });
  test('[STO-06] 逐次鉴权代理替代预签名：撤销登录会话后原下载链接失效',async()=>{
    const me=await call('GET','/api/auth/me',undefined,cookieMember);expect(me.statusCode).toBe(200);expect((await call('POST','/api/auth/logout',{},cookieMember)).statusCode).toBe(200);expect((await call('GET',`/api/artifacts/${imageId}`,undefined,cookieMember)).statusCode).toBe(401);
    // 预签名URL过期子场景为 N/A：产品未签发这种URL；上述断言为实际代理访问机制。
    expect((await call('GET',`/api/artifacts/${videoId}`,undefined,cookieMember,{range:'bytes=0-127'})).statusCode).toBe(401);
  });
  test('[STO-07] 跨日归档重试沿用首次创建日期，缩略图沿用父资产日期',async()=>{
    const historical=await store.prepare(owner('generated'),'image/png','png','跨日图片.png');createdIds.add(historical.id);const date='2026-09-07',key=objectKey({environment:'test',accountId:account.userId,sessionId,date,category:'images',assetId:historical.id,ext:'png'});
    await system.db.update(t.artifacts).set({storageDate:date,objectKey:key,status:'archive_failed'}).where(eq(t.artifacts.id,historical.id));
    const ready=await store.put(owner('generated'),png,'image/png','跨日图片.png',historical.id);expect(ready.storageDate).toBe(date);expect((await store.get(access(),historical.id)).bytes).toEqual(png);
    const thumb=await store.thumbnail(access(),historical.id);createdIds.add(thumb.id);expect(thumb.storageDate).toBe(date);expect((await store.record(access(),thumb.id)).objectKey).toContain(`/${date}/thumbnails/`);
  });
  test('[STO-08] 真实视频Range支持首段、中段和尾部，错误范围返回416',async()=>{
    for(const range of ['bytes=0-127','bytes=128-255','bytes=-64']){const response=await call('GET',`/api/artifacts/${videoId}`,undefined,cookieA,{range});expect(response.statusCode).toBe(206);expect(response.headers['content-range']).toMatch(/^bytes \d+-\d+\/\d+$/);expect(response.rawPayload.length).toBe(range==='bytes=-64'?64:128);}
    const response=await call('GET',`/api/artifacts/${videoId}`,undefined,cookieA,{range:'bytes=999999999-'});expect(response.statusCode).toBe(416);
  });
  test('[STO-09] 存储断连保留完整缓存和失败状态，恢复真实MinIO不重新生成',async()=>{
    const underlying=store.storage;
    const unavailable:StorageService={ready:()=>underlying.ready(),head:k=>underlying.head(k),read:(k,r)=>underlying.read(k,r),delete:k=>underlying.delete(k),close:()=>{},put:async(_key,body)=>{for await(const chunk of body)void chunk;throw new AppError(503,'测试注入：对象存储连接中断','STORAGE_UNAVAILABLE');}};
    const failed=new AssetStore(system.db,env,unavailable),name=`断连恢复-${randomUUID()}.wav`;
    await expect(failed.put(owner('generated'),Readable.from([wav.subarray(0,6000),wav.subarray(6000)]),'audio/wav',name)).rejects.toThrow('连接中断');const [record]=await system.db.select().from(t.artifacts).where(and(eq(t.artifacts.accountId,account.userId),eq(t.artifacts.name,name)));createdIds.add(record.id);expect(record.status).toBe('archive_failed');expect(record.sha256).toBe(sha256(wav));
    const recovered=await store.retryCached(access(),record.id);expect(recovered.id).toBe(record.id);expect(recovered.status).toBe('ready');expect((await store.get(access(),record.id)).bytes).toEqual(wav);
    const incompleteName=`半截缓存-${randomUUID()}.wav`,interrupted=Readable.from((async function*(){yield wav.subarray(0,6000);throw new Error('测试注入：上游传输中断');})());await expect(store.put(owner('generated'),interrupted,'audio/wav',incompleteName)).rejects.toThrow('中断');const [partial]=await system.db.select().from(t.artifacts).where(and(eq(t.artifacts.accountId,account.userId),eq(t.artifacts.name,incompleteName)));expect(partial.status).toBe('archive_failed');expect(partial.sha256).toBe('');await expect(store.retryCached(access(),partial.id)).rejects.toThrow('未完整');
  });
  test('[STO-10] 同一衍生任务重复执行复用assetId，不重复创建对象',async()=>{
    const a=await store.thumbnail(access(),imageId),b=await store.thumbnail(access(),imageId);createdIds.add(a.id);expect(a.id).toBe(b.id);const rows=await system.db.select().from(t.artifacts).where(and(eq(t.artifacts.parentAssetId,imageId),eq(t.artifacts.source,'derived')));expect(rows).toHaveLength(1);
    // 外部收费生成不重复由 JOB-02/JOB-03 的真实Worker请求计数共同验证。
  });
  test('[STO-09] 归档核对CAS不会复活并发删除对象或覆盖新上传状态',async()=>{
    for(const state of ['deleted','uploading'] as const){const asset=await save(png,'image/png',`并发核对-${state}.png`);await system.db.update(t.artifacts).set({status:'archive_failed'}).where(eq(t.artifacts.id,asset.id));const underlying=store.storage;
      const concurrent:StorageService={ready:()=>underlying.ready(),put:(key,body,mime)=>underlying.put(key,body,mime),head:key=>underlying.head(key),delete:key=>underlying.delete(key),close:()=>{},read:async(key,range)=>{
        if(state==='deleted'){const opened=await underlying.read(key,range);await store.delete(access(),asset.id);return opened;}
        await system.db.update(t.artifacts).set({status:'uploading'}).where(eq(t.artifacts.id,asset.id));throw new AppError(503,'测试注入：核对中其他上传取得记录','STORAGE_UNAVAILABLE');
      }};
      await expect(new AssetStore(system.db,env,concurrent).reconcile(access(),asset.id)).rejects.toThrow('其他操作修改');const [row]=await system.db.select().from(t.artifacts).where(eq(t.artifacts.id,asset.id));expect(row.status).toBe(state);if(state==='deleted')expect(row.deletedAt).not.toBeNull();else await system.db.update(t.artifacts).set({status:'upload_failed'}).where(eq(t.artifacts.id,asset.id));
    }
  });
  test('[STO-11][ASSET-01][ASSET-02] 上传超限、伪类型、路径和SSRF拒绝',async()=>{
    expect((await upload(Buffer.from('<html>恶意类型</html>'),'image/png','伪造.png')).statusCode).toBe(400);
    await expect(store.prepare(owner(),'image/png','png','../escape.png')).rejects.toThrow('名称');
    const limited=new AssetStore(system.db,{...env,ASSET_MAX_BYTES:1024});try{await expect(limited.put(owner(),wav,'audio/wav','超限.wav')).rejects.toThrow('限制');}finally{limited.storage.close();}
    await expect(validateUrl('http://127.0.0.1/private')).rejects.toThrow();await expect(validateUrl('http://169.254.169.254/latest/meta-data')).rejects.toThrow();
  });
  test('[STO-09][STO-14] 迟到归档失败不覆盖ready，重复删除只能由一个操作领取',async()=>{
    const asset=await save(png,'image/png','删除领取.png');await expect(store.archiveFailed(access(),asset.id)).rejects.toThrow('不能覆盖');expect((await store.record(access(),asset.id)).status).toBe('ready');
    let release!:()=>void,entered!:()=>void,calls=0;const gate=new Promise<void>(resolve=>{release=resolve;}),claimed=new Promise<void>(resolve=>{entered=resolve;}),underlying=store.storage;
    const controlled:StorageService={ready:()=>underlying.ready(),put:(key,body,mime)=>underlying.put(key,body,mime),head:key=>underlying.head(key),read:(key,range)=>underlying.read(key,range),close:()=>{},delete:async key=>{calls++;entered();await gate;await underlying.delete(key);}};
    const deleting=new AssetStore(system.db,env,controlled).delete(access(),asset.id);await claimed;try{await expect(store.delete(access(),asset.id)).rejects.toThrow('正在进行');expect(calls).toBe(1);}finally{release();await deleting;}
    const [row]=await system.db.select().from(t.artifacts).where(eq(t.artifacts.id,asset.id));expect(row.status).toBe('deleted');expect(row.deletedAt).not.toBeNull();
  });
  test('[STO-12] 环境前缀隔离，缺失存储配置不回退本地文件',async()=>{
    const unavailable=new MinioStorage({...env,MINIO_ENDPOINT:undefined,MINIO_ACCESS_KEY:undefined,MINIO_SECRET_KEY:undefined});try{await expect(unavailable.ready()).rejects.toThrow('未回退');}finally{unavailable.close();}
    await expect(store.storage.put(`prod/accounts/${account.userId}/不允许`,Readable.from([png]),'image/png')).rejects.toThrow();
    const rows=await system.db.select().from(t.artifacts).where(eq(t.artifacts.accountId,account.userId));expect(rows.every(r=>r.objectKey?.startsWith(`test/accounts/${account.userId}/`))).toBe(true);
  });
  test('[STO-09][STO-14] deleting近期不重复领取，超过恢复窗口仅续删本轮对象',async()=>{
    const asset=await save(png,'image/png','中断删除恢复.png'),row=await store.record(access(),asset.id);await system.db.update(t.artifacts).set({status:'deleting',updatedAt:new Date()}).where(eq(t.artifacts.id,asset.id));await expect(store.reconcile(access(),asset.id)).rejects.toThrow('仍可能在进行');expect((await store.storage.head(row.objectKey!)).size).toBe(png.length);
    await system.db.update(t.artifacts).set({updatedAt:new Date(Date.now()-660000)}).where(eq(t.artifacts.id,asset.id));expect((await store.reconcile(access(),asset.id)).status).toBe('deleted');await expect(store.storage.head(row.objectKey!)).rejects.toThrow();const [deleted]=await system.db.select().from(t.artifacts).where(eq(t.artifacts.id,asset.id));expect(deleted.deletedAt).not.toBeNull();
  });
  test('[STO-13] 资产响应和列表不暴露对象URL、对象key或存储秘密',async()=>{
    const list=await call('GET',`/api/asset-sessions/${sessionId}/assets`);expect(list.statusCode).toBe(200);expect(/objectKey|bucket|remoteSource|https?:\/\//.test(list.body)).toBe(false);expect([env.MINIO_ACCESS_KEY,env.MINIO_SECRET_KEY,env.MYSQL_PASSWORD].filter(Boolean).some(secret=>list.body.includes(secret!))).toBe(false);
    const download=await call('GET',`/api/artifacts/${imageId}?download=1`);expect(download.headers.location).toBeUndefined();expect(download.headers['x-content-type-options']).toBe('nosniff');
  });
  test('[STO-09][STO-11] reconcile不能绕过配额且stale uploading不会重复计量',async()=>{
    const asset=await save(png,'image/png','核对容量.png');await system.db.update(t.artifacts).set({status:'archive_failed'}).where(eq(t.artifacts.id,asset.id));const rows=await system.db.select().from(t.artifacts).where(and(eq(t.artifacts.accountId,account.userId),isNull(t.artifacts.deletedAt)));const used=rows.filter(row=>['ready','uploading'].includes(row.status)).reduce((sum,row)=>sum+row.size,0);
    const denied=new AssetStore(system.db,{...env,ASSET_ACCOUNT_MAX_BYTES:used+png.length-1});try{await expect(denied.reconcile(access(),asset.id)).rejects.toMatchObject({code:'ASSET_QUOTA_EXCEEDED'});expect((await store.record(access(),asset.id)).status).toBe('archive_failed');}finally{denied.storage.close();}
    await system.db.update(t.artifacts).set({status:'uploading',updatedAt:new Date(Date.now()-660000)}).where(eq(t.artifacts.id,asset.id));const exact=new AssetStore(system.db,{...env,ASSET_ACCOUNT_MAX_BYTES:used+png.length});try{expect((await exact.reconcile(access(),asset.id)).status).toBe('ready');}finally{exact.storage.close();}
  });
  test('[STO-11] 账号剩余容量不足在MinIO写入前拒绝，并发上传不突破总配额',async()=>{
    const used=async()=>{const rows=await system.db.select().from(t.artifacts).where(and(eq(t.artifacts.accountId,account.userId),isNull(t.artifacts.deletedAt)));return rows.filter(row=>['ready','uploading'].includes(row.status)).reduce((bytes,row)=>bytes+row.size,0);};
    const name=`容量不足-${randomUUID()}.png`,insufficient=new AssetStore(system.db,{...env,ASSET_ACCOUNT_MAX_BYTES:(await used())+png.length-1});try{await expect(insufficient.put(owner(),png,'image/png',name)).rejects.toMatchObject({code:'ASSET_QUOTA_EXCEEDED',statusCode:413});const [row]=await system.db.select().from(t.artifacts).where(and(eq(t.artifacts.accountId,account.userId),eq(t.artifacts.name,name)));expect(row.status).toBe('upload_failed');await expect(store.storage.head(row.objectKey!)).rejects.toThrow();}finally{insufficient.storage.close();}
    const budget=(await used())+png.length,limited=new AssetStore(system.db,{...env,ASSET_ACCOUNT_MAX_BYTES:budget});try{const names=[`并发容量A-${randomUUID()}.png`,`并发容量B-${randomUUID()}.png`],results=await Promise.allSettled(names.map(filename=>limited.put(owner(),png,'image/png',filename)));expect(results.filter(result=>result.status==='fulfilled')).toHaveLength(1);const failed=results.find(result=>result.status==='rejected') as PromiseRejectedResult;expect(failed.reason).toMatchObject({code:'ASSET_QUOTA_EXCEEDED'});expect(await used()).toBe(budget);}finally{limited.storage.close();}
  });
  test('[STO-14] 真实MinIO上传、流式读回、SHA256核对和定向删除闭环',async()=>{
    const value=await save(wav,'audio/wav','闭环删除.wav'),record=await store.record(access(),value.id);expect((await store.storage.head(record.objectKey!)).size).toBe(wav.length);const response=await call('GET',`/api/artifacts/${value.id}`);expect(sha256(response.rawPayload)).toBe(sha256(wav));
    const deleted=await call('DELETE',`/api/artifacts/${value.id}`,{});expect(deleted.statusCode).toBe(200);expect((await call('GET',`/api/artifacts/${value.id}`)).statusCode).toBe(404);await expect(store.storage.head(record.objectKey!)).rejects.toThrow();const [row]=await system.db.select().from(t.artifacts).where(eq(t.artifacts.id,value.id));expect(row.status).toBe('deleted');expect(row.deletedAt).not.toBeNull();
    const pending=await store.prepare(owner(),'image/png','png','正在上传不可删除.png');await system.db.update(t.artifacts).set({status:'uploading'}).where(eq(t.artifacts.id,pending.id));expect((await call('DELETE',`/api/artifacts/${pending.id}`,{})).statusCode).toBe(409);await system.db.update(t.artifacts).set({status:'upload_failed'}).where(eq(t.artifacts.id,pending.id));
  });
});
