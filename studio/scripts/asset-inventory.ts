import { readFile,mkdir,writeFile,readdir } from 'node:fs/promises';
import { resolve } from 'node:path';
import { eq } from 'drizzle-orm';
import sharp from 'sharp';
import { loadEnvironment } from './cli';
import * as t from '../packages/database/index';
import { sha256 } from '../packages/domain/security';

const env=loadEnvironment(process.argv.includes('--test')),{db,pool}=t.connectDatabase(env);
try{
  const rows=await db.select().from(t.artifacts).where(eq(t.artifacts.storageBackend,'legacy_local'));
  const inventory=[];
  for(const row of rows){
    let exists=false,hashMatches=false,imageDecodable:boolean|null=null;
    if(/^[a-f0-9-]{36}$/.test(row.id))try{const bytes=await readFile(resolve(env.ASSET_DIRECTORY,row.id));exists=true;hashMatches=sha256(bytes)===row.sha256;if(row.mime.startsWith('image/')){try{await sharp(bytes,{limitInputPixels:40_000_000}).stats();imageDecodable=true;}catch{imageDecodable=false;}}}catch{/* 缺失文件也必须进入清单，不修改原记录。 */}
    const [run]=row.attemptId?await db.select({id:t.runs.id,userId:t.runs.userId,conversationId:t.runs.conversationId}).from(t.runs).innerJoin(t.attempts,eq(t.attempts.runId,t.runs.id)).where(eq(t.attempts.id,row.attemptId)):[];
    inventory.push({assetId:row.id,workspaceId:row.workspaceId,proposedAccountId:run?.userId??null,proposedSessionId:run?.conversationId??null,mime:row.mime,sizeBytes:row.size,sha256:row.sha256,createdAt:row.createdAt.toISOString(),exists,hashMatches,imageDecodable,status:'等待用户确认迁移；原文件与数据库未改动'});
  }
  const files=await readdir(env.ASSET_DIRECTORY).catch(()=>[]),unlinkedLocalIds=files.filter(id=>/^[a-f0-9-]{36}$/.test(id)&&!rows.some(row=>row.id===id));
  await mkdir('output/storage',{recursive:true});const path=`output/storage/legacy-inventory-${env.APP_ENV}.json`;
  await writeFile(path,JSON.stringify({environment:env.APP_ENV,createdAt:new Date().toISOString(),readOnly:true,inventory,unlinkedLocalIds},null,2));
  console.log(JSON.stringify({environment:env.APP_ENV,legacyRecords:rows.length,missing:inventory.filter(x=>!x.exists).length,hashMismatch:inventory.filter(x=>x.exists&&!x.hashMatches).length,damagedImages:inventory.filter(x=>x.imageDecodable===false).length,unlinkedLocalFiles:unlinkedLocalIds.length,report:path}));
}finally{await pool.end();}
