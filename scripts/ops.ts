import { mkdir,writeFile,readFile,copyFile } from 'node:fs/promises';
import { resolve } from 'node:path';
import { randomBytes,randomUUID,createHash } from 'node:crypto';
import { createReadStream,createWriteStream } from 'node:fs';
import { Transform } from 'node:stream';
import { pipeline } from 'node:stream/promises';
import { fileTypeFromFile } from 'file-type';
import type { RowDataPacket } from 'mysql2';
import { connectDatabase } from '../packages/database/index';
import type { Env } from '../packages/domain/env';
import { AppError,decrypt,sha256 } from '../packages/domain/security';
import { MinioStorage,objectKey,storageDate } from '../packages/domain/storage';
import { assertCurrentBackupCoverage,assertLegacyBackupCoverage,legacyBackupTables } from './backup-coverage';

const tables=legacyBackupTables;
type Backup={schemaVersion:1;createdAt:string;keyFingerprint:string;tables:Record<string,RowDataPacket[]>;assets:{id:string;hash:string}[]};
async function verifyDatabaseCoverage(query:(sql:string)=>Promise<[RowDataPacket[],unknown]>) {
  // 不能只信任编译时白名单；任何新增表（包括迁移记录）都不能被静默漏掉。
  const [found]=await query('SELECT TABLE_NAME AS table_name FROM information_schema.tables WHERE TABLE_SCHEMA=DATABASE()');
  const [objects]=await query("SELECT DISTINCT TABLE_NAME AS table_name FROM information_schema.columns WHERE TABLE_SCHEMA=DATABASE() AND COLUMN_NAME IN ('object_key','storage_key')");
  if(found.some(row=>typeof row.table_name!=='string')||objects.some(row=>typeof row.table_name!=='string'))throw new AppError(503,'无法确认备份覆盖范围，未生成成功报告','BACKUP_INVENTORY_UNAVAILABLE');
  assertLegacyBackupCoverage({tables:found.map(row=>row.table_name as string),objectStorageTables:objects.map(row=>row.table_name as string)});
}
export async function runBackup(env:Env){
  assertCurrentBackupCoverage();
  const directory=resolve('data/backups',new Date().toISOString().replace(/[:.]/g,'-')),assetsDir=resolve(directory,'assets');await mkdir(assetsDir,{recursive:true,mode:0o700});
  const {pool}=connectDatabase(env),conn=await pool.getConnection(),storage=new MinioStorage(env);
  const backup:Backup={schemaVersion:1,createdAt:new Date().toISOString(),keyFingerprint:sha256(env.CREDENTIAL_ENCRYPTION_KEY),tables:{},assets:[]};
  try{await verifyDatabaseCoverage(sql=>conn.query<RowDataPacket[]>(sql));await conn.query('SET TRANSACTION ISOLATION LEVEL REPEATABLE READ');await conn.query('START TRANSACTION WITH CONSISTENT SNAPSHOT');for(const name of tables){const [rows]=await conn.query<RowDataPacket[]>('SELECT * FROM `'+name+'`');backup.tables[name]=rows;}
    for(const a of backup.tables.artifacts.filter(a=>a.status==='ready'&&!a.deleted_at)){
      if(!/^[a-f0-9-]{36}$/.test(String(a.id)))throw new AppError(500,'备份资产标识无效');
      const source=a.storage_backend==='minio'?(await storage.read(a.object_key)).body:createReadStream(resolve(env.ASSET_DIRECTORY,a.id)),hash=createHash('sha256');
      await pipeline(source,new Transform({transform(chunk,_encoding,callback){hash.update(chunk);callback(null,chunk);}}),createWriteStream(resolve(assetsDir,a.id),{flags:'wx',mode:0o600}));
      if(hash.digest('hex')!==a.sha256)throw new AppError(500,'备份资产哈希不匹配');backup.assets.push({id:a.id,hash:a.sha256});
    }
    await conn.commit();await writeFile(resolve(directory,'backup.json'),JSON.stringify(backup),{flag:'wx',mode:0o600});
    await writeFile(resolve(directory,'manifest.json'),JSON.stringify({schemaVersion:1,createdAt:backup.createdAt,counts:Object.fromEntries(tables.map(t=>[t,backup.tables[t].length])),assets:backup.assets.length,backupHash:sha256(JSON.stringify(backup))},null,2),{flag:'wx',mode:0o600});
    console.log('备份完成，私密文件目录：'+directory);return directory;
  }catch(error){await conn.rollback();throw error;}finally{storage.close();conn.release();await pool.end();}
}
export async function runRestoreVerify(env:Env,directory:string){
  assertCurrentBackupCoverage();
  if(env.APP_ENV!=='test'||env.MYSQL_DATABASE!==env.TEST_DATABASE_CONFIRMED)throw new AppError(400,'恢复演练仅允许已确认测试库');
  const root=resolve(directory);if(!root.startsWith(resolve('data/backups')+'/'))throw new AppError(400,'恢复输入必须来自本项目备份目录');
  const backup=JSON.parse(await readFile(resolve(root,'backup.json'),'utf8')) as Backup;
  const manifest=JSON.parse(await readFile(resolve(root,'manifest.json'),'utf8')) as {backupHash:string};if(sha256(JSON.stringify(backup))!==manifest.backupHash)throw new AppError(400,'备份校验失败');
  if(backup.schemaVersion!==1||backup.keyFingerprint!==sha256(env.CREDENTIAL_ENCRYPTION_KEY))throw new AppError(400,'备份版本或主密钥引用不匹配');
  const prefix='restore_'+randomBytes(5).toString('hex')+'_',restoredAssets=resolve('data/restores',prefix,'assets');await mkdir(restoredAssets,{recursive:true,mode:0o700});const {pool}=connectDatabase(env),storage=new MinioStorage(env);let keyCount=0;const restoreAccountId=randomUUID(),restoreSessionId=randomUUID(),createdKeys:string[]=[];let verified:Record<string,unknown>|undefined,verificationError:unknown;
  async function fileHash(path:string){const h=createHash('sha256');for await(const b of createReadStream(path))h.update(b);return h.digest('hex');}
  try{
    await verifyDatabaseCoverage(sql=>pool.query<RowDataPacket[]>(sql));
    assertLegacyBackupCoverage({tables:Object.keys(backup.tables),objectStorageTables:['artifacts']});
    for(const name of tables){const destination=prefix+name;await pool.query('CREATE TABLE `'+destination+'` LIKE `'+name+'`');
      const [columns]=await pool.query<RowDataPacket[]>('SHOW COLUMNS FROM `'+name+'`');const types=new Map(columns.map(c=>[String(c.Field),String(c.Type)]));
      for(const row of backup.tables[name]){const entries=Object.entries(row);if(entries.some(([k])=>!types.has(k)))throw new AppError(400,'备份包含未知列');const values=entries.map(([k,v])=>types.get(k)==='json'&&v!==null?JSON.stringify(v):types.get(k)?.startsWith('timestamp')&&v?new Date(String(v)):v);await pool.execute('INSERT INTO `'+destination+'` ('+entries.map(([k])=>'`'+k+'`').join(',')+') VALUES ('+values.map(()=>'?').join(',')+')',values);}
      const [[count]]=await pool.query<RowDataPacket[]>('SELECT COUNT(*) AS count FROM `'+destination+'`');if(Number(count.count)!==backup.tables[name].length)throw new AppError(500,'恢复行数核对失败');
    }
    for(const a of backup.assets){
      if(!/^[a-f0-9-]{36}$/.test(a.id))throw new AppError(400,'恢复资产标识无效');const source=resolve(root,'assets',a.id);if(await fileHash(source)!==a.hash)throw new AppError(500,'恢复前资产校验失败');await copyFile(source,resolve(restoredAssets,a.id));if(await fileHash(resolve(restoredAssets,a.id))!==a.hash)throw new AppError(500,'恢复后资产校验失败');
      const row=backup.tables.artifacts.find(x=>x.id===a.id)!,detected=await fileTypeFromFile(source);if(!detected||detected.mime!==row.mime)throw new AppError(400,'备份文件类型与记录不匹配');
      const key=objectKey({environment:'test',accountId:restoreAccountId,sessionId:restoreSessionId,date:storageDate(),category:detected.mime.startsWith('video/')?'videos':detected.mime.startsWith('image/')?'images':detected.mime.startsWith('audio/')?'audio':'attachments',assetId:randomUUID(),ext:detected.ext});createdKeys.push(key);
      await storage.put(key,createReadStream(source),detected.mime);const reopened=await storage.read(key),hash=createHash('sha256');for await(const b of reopened.body)hash.update(b);if(hash.digest('hex')!==a.hash)throw new AppError(500,'MinIO 恢复回读校验失败');
    }
    const [keys]=await pool.query<RowDataPacket[]>('SELECT ciphertext FROM `'+prefix+'credentials`');for(const k of keys){decrypt(k.ciphertext,env.CREDENTIAL_ENCRYPTION_KEY);keyCount++;}
    const [[orphans]]=await pool.query<RowDataPacket[]>('SELECT COUNT(*) AS count FROM `'+prefix+'memberships` m LEFT JOIN `'+prefix+'users` u ON m.user_id=u.id LEFT JOIN `'+prefix+'workspaces` w ON m.workspace_id=w.id WHERE u.id IS NULL OR w.id IS NULL');if(Number(orphans.count))throw new AppError(500,'恢复后权限关系核对失败');
    const [usage]=await pool.query<RowDataPacket[]>('SELECT id,usage FROM `'+prefix+'attempts`');for(const row of usage){const original=backup.tables.attempts.find(a=>a.id===row.id);if(JSON.stringify(row.usage)!==JSON.stringify(original?.usage))throw new AppError(500,'恢复后用量核对失败');}
    verified={scope:'独立测试表恢复、文件 SHA-256、MinIO 新测试前缀恢复回读；未切换业务表，未把恢复数据交给 Worker，未迁移旧本地资产',prefix,restoreAccountId,tableCount:tables.length,rows:Object.values(backup.tables).reduce((n,r)=>n+r.length,0),assets:backup.assets.length,credentialReferences:keyCount};
  }catch(error){verificationError=error;}
  let cleanupFailures=0;for(const key of createdKeys){try{await storage.delete(key);}catch{cleanupFailures++;}}storage.close();await pool.end();
  if(verificationError)throw verificationError;if(cleanupFailures)throw new AppError(503,`恢复校验对象清理失败：${cleanupFailures} 个，仅限本轮前缀，未写 PASS 报告`);
  const report={status:'PASS',...verified,cleanup:{requested:createdKeys.length,deleted:createdKeys.length},createdAt:new Date().toISOString()};await mkdir('output/ops',{recursive:true});await writeFile('output/ops/restore-'+prefix+'.json',JSON.stringify(report,null,2));console.log(JSON.stringify(report));return report;
}
