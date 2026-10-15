import { readMigrationFiles } from 'drizzle-orm/migrator';
import { resolve } from 'node:path';
import type { RowDataPacket } from 'mysql2';
import { loadEnvironment } from './cli';
import { connectDatabase, migrateDatabase } from '../packages/database';

// Additive-only rollout: refuse to bundle unknown or destructive pending work.
const env=loadEnvironment(true),{pool}=connectDatabase(env);
try{
  const files=readMigrationFiles({migrationsFolder:resolve('packages/database/migrations')});
  const [recorded]=await pool.query<RowDataPacket[]>('SELECT hash,created_at FROM __drizzle_migrations ORDER BY created_at');
  for(const row of recorded){const migration=files.find(file=>file.folderMillis===Number(row.created_at));if(!migration||migration.hash!==row.hash)throw new Error('历史迁移指纹不一致，需要人工核对');}
  const latest=Number(recorded.at(-1)?.created_at??0),pending=files.filter(file=>file.folderMillis>latest);
  if(pending.length>1||pending.some(file=>file.sql.some(sql=>!/^\s*(CREATE TABLE `agent_api_keys`|CREATE INDEX `agent_api_keys_owner`)/.test(sql))))throw new Error('存在其他待执行迁移，本脚本不会混合执行');
  console.log(JSON.stringify({environment:env.APP_ENV,pendingMigrations:pending.length,operation:'CREATE agent_api_keys only',existingData:'preserved',rollback:'disable endpoints; retain key table for recovery'}));
  if(process.argv.includes('--apply')){await migrateDatabase(env);console.log('API Key 增量迁移完成，已有业务数据未修改。');}
}finally{await pool.end();}
