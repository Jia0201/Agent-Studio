import { createHash,randomUUID } from 'node:crypto';
import { Readable } from 'node:stream';
import { basename,resolve } from 'node:path';
import { readFile,mkdir,unlink,rename } from 'node:fs/promises';
import { pipeline } from 'node:stream/promises';
import { createWriteStream } from 'node:fs';
import sharp from 'sharp';
import { createReadStream } from 'node:fs';
import { fileTypeFromBuffer } from 'file-type';
import { and,eq,inArray,isNull,ne,sum } from 'drizzle-orm';
import { artifacts,businessSessions,users,type Database } from '../database/index';
import { AppError,encrypt,sha256 } from './security';
import { objectKey,storageDate,MinioStorage,type StorageService,type AssetCategory } from './storage';
import type { Env } from './env';
export type AssetAccess={accountId:string;workspaceId:string};
export type AssetOwner=AssetAccess&{sessionId:string;runId?:string;attemptId?:string;source?:'upload'|'generated'|'derived';parentAssetId?:string};
const allowed=new Set(['image/png','image/jpeg','image/webp','audio/mpeg','audio/wav','audio/x-wav','audio/flac','audio/ogg','audio/aac','video/mp4','video/webm']);
const aliases:Record<string,string>={'audio/x-wav':'audio/wav','audio/mp3':'audio/mpeg'};
type RemoteMediaCategory=Extract<AssetCategory,'images'|'videos'|'audio'>;
const mediaCategory=(mime:string):RemoteMediaCategory=>mime.startsWith('image/')?'images':mime.startsWith('video/')?'videos':'audio';
export class AssetStore{
  readonly storage:StorageService;
  constructor(private db:Database,private env:Env,storage?:StorageService){this.storage=storage??new MinioStorage(env);}
  async authorizeSession(owner:AssetOwner){const [session]=await this.db.select().from(businessSessions).where(and(eq(businessSessions.id,owner.sessionId),eq(businessSessions.accountId,owner.accountId),eq(businessSessions.workspaceId,owner.workspaceId)));if(!session)throw new AppError(404,'业务会话不存在');}
  async record(access:AssetAccess,id:string){const [row]=await this.db.select().from(artifacts).where(and(eq(artifacts.id,id),eq(artifacts.workspaceId,access.workspaceId),eq(artifacts.accountId,access.accountId),isNull(artifacts.deletedAt)));if(!row||!row.sessionId)throw new AppError(404,'资产不存在');await this.authorizeSession({...access,sessionId:row.sessionId});return row;}
  async reserveRemote(owner:AssetOwner,name:string,url:string,category:RemoteMediaCategory='images'){
    await this.authorizeSession(owner);if(name!==basename(name)||name.includes('\\')||name.length>160||[...name].some(c=>c.charCodeAt(0)<32))throw new AppError(400,'文件名称无效');
    const logicalKey=sha256((owner.attemptId??'')+'|'+name+'|'+(owner.parentAssetId??''));
    const [existing]=await this.db.select().from(artifacts).where(eq(artifacts.logicalKey,logicalKey));if(existing)return this.record(owner,existing.id);
    const id=randomUUID(),environment=({development:'dev',test:'test',production:'prod'} as const)[this.env.APP_ENV];
    // 下载尚未产生可检测的字节时先持久化归档意图；实际类型确认后、第一次对象写入前绑定最终 Key，之后不可更改。
    try{await this.db.insert(artifacts).values({id,workspaceId:owner.workspaceId,accountId:owner.accountId,sessionId:owner.sessionId,runId:owner.runId??null,attemptId:owner.attemptId??null,environment,bucket:'studio',storageDate:storageDate(),category,name,mime:'application/octet-stream',size:0,sha256:'',status:'pending',source:'generated',logicalKey,storageBackend:'minio',remoteSource:{url:encrypt(url,this.env.CREDENTIAL_ENCRYPTION_KEY),error:null}});}catch(error){const [r]=await this.db.select().from(artifacts).where(eq(artifacts.logicalKey,logicalKey));if(r)return this.record(owner,r.id);throw error;}return this.record(owner,id);
  }
  async archiveFailed(access:AssetAccess,id:string){
    const row=await this.record(access,id);if(row.status==='archive_failed')return;
    const [changed]=await this.db.update(artifacts).set({status:'archive_failed'}).where(and(eq(artifacts.id,id),eq(artifacts.status,'pending'),isNull(artifacts.deletedAt)));
    if(changed.affectedRows!==1)throw new AppError(409,'资产状态已被其他操作修改，不能覆盖归档状态');
  }
  async prepare(owner:AssetOwner,mime:string,ext:string,name:string,category?:AssetCategory,remoteUrl?:string){
    await this.authorizeSession(owner);if(name!==basename(name)||name.includes('\\')||[...name].some(c=>c.charCodeAt(0)<32)||name.length>160)throw new AppError(400,'文件名称无效');
    const parent=owner.parentAssetId?await this.record(owner,owner.parentAssetId):undefined;
    if(parent&&(parent.sessionId!==owner.sessionId||!parent.storageDate))throw new AppError(400,'衍生资产必须沿用原资产会话和日期');
    const id=randomUUID(),date=parent?.storageDate??storageDate(),environment=({development:'dev',test:'test',production:'prod'} as const)[this.env.APP_ENV];
    const cat=category??(owner.source==='derived'?'thumbnails':mime.startsWith('image/')?'images':mime.startsWith('video/')?'videos':mime.startsWith('audio/')?'audio':'attachments');
    const key=objectKey({environment,accountId:owner.accountId,sessionId:owner.sessionId,date,category:cat,assetId:id,ext});
    const logicalKey=(owner.attemptId||owner.parentAssetId)&&owner.source!=='upload'?sha256((owner.attemptId??'')+'|'+name+'|'+(owner.parentAssetId??'')):null;
    if(logicalKey){const [existing]=await this.db.select().from(artifacts).where(eq(artifacts.logicalKey,logicalKey));if(existing)return this.record(owner,existing.id);}
    try{await this.db.insert(artifacts).values({id,workspaceId:owner.workspaceId,accountId:owner.accountId,sessionId:owner.sessionId,runId:owner.runId??null,attemptId:owner.attemptId??null,environment,bucket:'studio',objectKey:key,storageDate:date,category:cat,name,mime,size:0,sha256:'',status:'pending',source:owner.source??'upload',logicalKey,storageBackend:'minio',parentAssetId:owner.parentAssetId??null,remoteSource:remoteUrl?{url:encrypt(remoteUrl,this.env.CREDENTIAL_ENCRYPTION_KEY),error:null}:null});}
    catch(error){if(logicalKey){const [existing]=await this.db.select().from(artifacts).where(eq(artifacts.logicalKey,logicalKey));if(existing)return this.record(owner,existing.id);}throw error;}return this.record(owner,id);
  }
  async put(owner:AssetOwner,input:Buffer|Readable,mime:string,name:string,retryId?:string,remoteUrl?:string){
    await this.authorizeSession(owner);const stream=Buffer.isBuffer(input)?Readable.from([input]):input,iterator=stream[Symbol.asyncIterator]();
    const first:Buffer[]=[];let peekSize=0;
    while(peekSize<4100){const step=await iterator.next();if(step.done)break;const b=Buffer.isBuffer(step.value)?step.value:Buffer.from(step.value);first.push(b);peekSize+=b.length;if(peekSize>this.env.ASSET_MAX_BYTES){stream.destroy();throw new AppError(413,'文件超出上传限制');}}
    const peek=Buffer.concat(first),detected=await fileTypeFromBuffer(peek);
    if(!detected||!allowed.has(detected.mime)||((aliases[detected.mime]??detected.mime)!==(aliases[mime]??mime)&&mime!=='application/octet-stream')){stream.destroy();throw new AppError(400,'实际文件类型不受支持或与 MIME 声明不一致');}
    let row=retryId?await this.record(owner,retryId):await this.prepare(owner,detected.mime,detected.ext,name,undefined,remoteUrl);
    const detectedCategory=mediaCategory(detected.mime);
    if(row.sessionId!==owner.sessionId||(row.remoteSource&&row.category!==detectedCategory)){stream.destroy();throw new AppError(400,'归档内容或会话与原始资产不匹配');}
    if(!row.objectKey&&row.remoteSource&&row.storageDate){
      const key=objectKey({environment:row.environment as 'dev'|'test'|'prod',accountId:owner.accountId,sessionId:owner.sessionId,date:row.storageDate,category:detectedCategory,assetId:row.id,ext:detected.ext});
      await this.db.update(artifacts).set({objectKey:key,mime:detected.mime,category:detectedCategory}).where(and(eq(artifacts.id,row.id),isNull(artifacts.objectKey)));row=await this.record(owner,row.id);
    }
    if(row.storageBackend!=='minio'||!row.objectKey||row.sessionId!==owner.sessionId||row.mime!==detected.mime){stream.destroy();throw new AppError(400,'归档重试与原始资产不匹配');}
    if(row.status==='ready'){stream.destroy();return this.public(row);}
    const claimed=await this.db.transaction(async tx=>{const [current]=await tx.select().from(artifacts).where(eq(artifacts.id,row.id)).for('update');if(!['pending','archive_failed','upload_failed'].includes(current.status))return false;await tx.update(artifacts).set({status:'uploading'}).where(eq(artifacts.id,row.id));return true;});if(!claimed){stream.destroy();throw new AppError(409,'该资产已有归档任务进行中');}
    const hash=createHash('sha256');let size=0;const max=this.env.ASSET_MAX_BYTES;const cachePath=this.cachePath(row.id)+(retryId?'.retry':'');
    const generated=owner.source==='generated'||owner.source==='derived';let cacheComplete=false;
    const data=Readable.from((async function*(){for(const b of first){size+=b.length;if(size>max)throw new AppError(413,'文件超出上传限制');hash.update(b);yield b;}while(true){const s=await iterator.next();if(s.done)break;const b=Buffer.isBuffer(s.value)?s.value:Buffer.from(s.value);size+=b.length;if(size>max)throw new AppError(413,'文件超出上传限制');hash.update(b);yield b;}})());
    try{
      // 先完成受控磁盘缓存再传对象存储；只有完整流结束后才持久化校验值，半截缓存不能重试。
      await mkdir(resolve(this.env.ASSET_DIRECTORY,'temporary'),{recursive:true,mode:0o700});
      await pipeline(data,createWriteStream(cachePath,{mode:0o600}));const checksum=hash.digest('hex');
      if(detected.mime.startsWith('image/')){try{await sharp(cachePath,{limitInputPixels:40_000_000}).stats();}catch{throw new AppError(400,'图片内容损坏或像素数量超限');}}
      if(retryId&&row.sha256&&row.sha256!==checksum)throw new AppError(409,'重试内容校验值与原资产不一致');
      cacheComplete=true;
      const withinQuota=await this.db.transaction(async tx=>{const [account]=await tx.select({id:users.id}).from(users).where(eq(users.id,owner.accountId)).for('update');if(!account)throw new AppError(404,'资产所属账号不存在');const [used]=await tx.select({bytes:sum(artifacts.size)}).from(artifacts).where(and(eq(artifacts.accountId,owner.accountId),ne(artifacts.id,row.id),inArray(artifacts.status,['uploading','ready']),isNull(artifacts.deletedAt)));const allowed=Number(used.bytes??0)+size<=this.env.ASSET_ACCOUNT_MAX_BYTES;const [recorded]=await tx.update(artifacts).set({size,sha256:checksum,...(!allowed?{status:generated?'archive_failed':'upload_failed'}:{}),updatedAt:new Date()}).where(and(eq(artifacts.id,row.id),eq(artifacts.status,'uploading'),isNull(artifacts.deletedAt)));if(recorded.affectedRows!==1)throw new AppError(409,'资产状态已经变化，完整缓存未绑定');return allowed;});
      if(!withinQuota)throw new AppError(413,'账号资产累计容量超出限制','ASSET_QUOTA_EXCEEDED');
      const info=await this.storage.put(row.objectKey,createReadStream(cachePath),detected.mime);
      if(size===0||info.size!==size||(info.mime&&info.mime!==detected.mime))throw new AppError(503,'MinIO 对象大小或类型核对失败','STORAGE_UNAVAILABLE');
      const [updated]=await this.db.update(artifacts).set({status:'ready',size,sha256:checksum,etag:info.etag,updatedAt:new Date()}).where(and(eq(artifacts.id,row.id),eq(artifacts.status,'uploading'),isNull(artifacts.deletedAt)));if(updated.affectedRows!==1)throw new AppError(409,'资产状态已经变化，需核对已上传对象');
      await unlink(cachePath).catch(()=>{});if(retryId)await unlink(this.cachePath(row.id)).catch(()=>{});return this.public({...row,status:'ready',size,sha256:checksum,etag:info.etag});
    }catch(error){if(generated&&cacheComplete&&retryId)await rename(cachePath,this.cachePath(row.id)).catch(()=>{});await this.db.update(artifacts).set({status:generated?'archive_failed':'upload_failed',updatedAt:new Date()}).where(and(eq(artifacts.id,row.id),eq(artifacts.status,'uploading'),isNull(artifacts.deletedAt)));throw error;}finally{data.destroy();stream.destroy();}
  }
  cachePath(id:string){if(!/^[a-f0-9-]{36}$/.test(id))throw new AppError(400,'资产标识无效');return resolve(this.env.ASSET_DIRECTORY,'temporary',id+'.cache');}
  async retryCached(access:AssetAccess,id:string){
    const row=await this.record(access,id);if(row.status!=='archive_failed'||!row.sessionId)throw new AppError(409,'资产不可重试');
    if(!row.size||!row.sha256)throw new AppError(409,'缓存未完整接收，需要重新归档远程结果或重新上传，不能重新生成');
    const hash=createHash('sha256');let size=0;
    try{for await(const b of createReadStream(this.cachePath(id))){size+=b.length;hash.update(b);}}catch{throw new AppError(409,'完整恢复缓存不可用');}
    if(size!==row.size||hash.digest('hex')!==row.sha256)throw new AppError(409,'恢复缓存不完整或校验失败');
    return this.put({...access,sessionId:row.sessionId,attemptId:row.attemptId??undefined,runId:row.runId??undefined,source:row.source==='derived'?'derived':'generated',parentAssetId:row.parentAssetId??undefined},createReadStream(this.cachePath(id)),row.mime,row.name,id);
  }
  async thumbnail(access:AssetAccess,id:string){const row=await this.get(access,id);if(!row.mime.startsWith('image/')||!row.sessionId)throw new AppError(400,'仅支持为图片生成缩略图');const bytes=await sharp(row.bytes,{limitInputPixels:40_000_000}).rotate().resize({width:480,height:480,fit:'inside',withoutEnlargement:true}).webp().toBuffer();return this.put({...access,sessionId:row.sessionId,attemptId:row.attemptId??undefined,runId:row.runId??undefined,parentAssetId:id,source:'derived'},bytes,'image/webp','thumbnail.webp');}
  async reconcile(access:AssetAccess,id:string){
    const row=await this.record(access,id);if(row.status==='ready')return this.public(row);
    if(row.storageBackend!=='minio')throw new AppError(409,'旧本地资产需经过迁移确认');
    if(row.status==='uploading'&&Date.now()-row.updatedAt.getTime()<600_000)throw new AppError(409,'资产仍可能在上传，稍后再核对');
    if(row.status==='deleting'){
      if(Date.now()-row.updatedAt.getTime()<600_000)throw new AppError(409,'资产删除仍可能在进行，稍后再核对');
      return this.finishDelete(row);
    }
    if(row.status==='delete_failed')return this.delete(access,id);
    if(!row.objectKey)throw new AppError(409,'资产尚未绑定对象位置');
    if(!['pending','uploading','upload_failed','archive_failed'].includes(row.status))throw new AppError(409,'资产状态不支持核对');
    if(row.size>0&&row.sha256){
      try{const opened=await this.storage.read(row.objectKey),hash=createHash('sha256');let size=0;
        for await(const b of opened.body){size+=b.length;if(size>row.size){opened.body.destroy();throw new AppError(409,'对象大小与记录不匹配');}hash.update(b);}
        if(size!==row.size||hash.digest('hex')!==row.sha256)throw new AppError(409,'对象与完整缓存的校验值不一致');
        await this.db.transaction(async tx=>{const [account]=await tx.select({id:users.id}).from(users).where(eq(users.id,access.accountId)).for('update');if(!account)throw new AppError(404,'资产所属账号不存在');const [used]=await tx.select({bytes:sum(artifacts.size)}).from(artifacts).where(and(eq(artifacts.accountId,access.accountId),ne(artifacts.id,id),inArray(artifacts.status,['uploading','ready']),isNull(artifacts.deletedAt)));if(Number(used.bytes??0)+row.size>this.env.ASSET_ACCOUNT_MAX_BYTES)throw new AppError(413,'账号资产累计容量超出限制','ASSET_QUOTA_EXCEEDED');const [changed]=await tx.update(artifacts).set({status:'ready',etag:opened.etag}).where(and(eq(artifacts.id,id),eq(artifacts.status,row.status),isNull(artifacts.deletedAt)));if(changed.affectedRows!==1)throw new AppError(409,'资产状态已被其他操作修改，请重新核对');});
        return this.public({...row,status:'ready',etag:opened.etag});
      }catch(error){if(error instanceof AppError&&(error.statusCode===409||error.code==='ASSET_QUOTA_EXCEEDED'))throw error;}
    }
    const status=row.source==='generated'||row.source==='derived'?'archive_failed':'upload_failed';
    const [changed]=await this.db.update(artifacts).set({status}).where(and(eq(artifacts.id,id),eq(artifacts.status,row.status),isNull(artifacts.deletedAt)));
    if(changed.affectedRows!==1)throw new AppError(409,'资产状态已被其他操作修改，请重新核对');
    return this.public({...row,status});
  }
  public(r:typeof artifacts.$inferSelect){return {id:r.id,name:r.name,mime:r.mime,size:r.size,sha256:r.sha256,status:r.status,sessionId:r.sessionId,storageDate:r.storageDate,category:r.category,parentAssetId:r.parentAssetId};}
  async open(access:AssetAccess,id:string,range?:string){const row=await this.record(access,id);if(row.status!=='ready')throw new AppError(409,'资产尚未完成归档');if(row.storageBackend==='legacy_local'){const bytes=await readFile(resolve(this.env.ASSET_DIRECTORY,row.id));if(sha256(bytes)!==row.sha256)throw new AppError(500,'旧资产校验失败');return {row,body:Readable.from([bytes]),size:bytes.length,etag:null,contentRange:undefined};}if(!row.objectKey)throw new AppError(409,'资产缺少对象定位信息');return {row,...await this.storage.read(row.objectKey,range)};}
  async get(access:AssetAccess,id:string){const opened=await this.open(access,id);const chunks:Buffer[]=[];let size=0;for await(const b of opened.body){size+=b.length;if(size>32*1024*1024){opened.body.destroy();throw new AppError(413,'模型输入资产超出 32 MiB 限制');}chunks.push(Buffer.from(b));}return {...opened.row,bytes:Buffer.concat(chunks)};}
  async finishDelete(row:typeof artifacts.$inferSelect){
    try{if(row.objectKey)await this.storage.delete(row.objectKey);const [changed]=await this.db.update(artifacts).set({status:'deleted',deletedAt:new Date(),updatedAt:new Date()}).where(and(eq(artifacts.id,row.id),eq(artifacts.status,'deleting'),isNull(artifacts.deletedAt)));if(changed.affectedRows!==1)throw new AppError(409,'资产删除状态已被其他操作修改');await unlink(this.cachePath(row.id)).catch(()=>{});await unlink(this.cachePath(row.id)+'.retry').catch(()=>{});return {id:row.id,status:'deleted'};}catch(error){await this.db.update(artifacts).set({status:'delete_failed'}).where(and(eq(artifacts.id,row.id),eq(artifacts.status,'deleting'),isNull(artifacts.deletedAt)));throw error;}
  }
  async delete(access:AssetAccess,id:string){const row=await this.record(access,id);if(row.storageBackend!=='minio')throw new AppError(409,'已有本地资产需要先确认迁移或删除方案');
    await this.db.transaction(async tx=>{const [current]=await tx.select().from(artifacts).where(eq(artifacts.id,id)).for('update');if(current.status==='uploading')throw new AppError(409,'资产正在上传，请完成或核对后再删除');if(current.status==='deleting')throw new AppError(409,'资产删除正在进行');if(current.deletedAt)throw new AppError(404,'资产不存在');await tx.update(artifacts).set({status:'deleting',updatedAt:new Date()}).where(eq(artifacts.id,id));});
    return this.finishDelete(row);}
}
