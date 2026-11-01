import {mkdir,writeFile} from 'node:fs/promises';
import {resolve} from 'node:path';
import type {RowDataPacket} from 'mysql2';
import {readMigrationFiles} from 'drizzle-orm/migrator';
import {loadEnvironment} from './cli';
import {connectDatabase,migrateDatabase} from '../packages/database';

// Deliberately limited to the additive configuration notification migration.
const env=loadEnvironment(true),{pool}=connectDatabase(env);
try{
  const files=readMigrationFiles({migrationsFolder:resolve('packages/database/migrations')});
  const [recorded]=await pool.query<RowDataPacket[]>('SELECT hash,created_at FROM __drizzle_migrations ORDER BY created_at');
  for(const row of recorded){const migration=files.find(file=>file.folderMillis===Number(row.created_at));if(!migration||migration.hash!==row.hash)throw new Error('Historical migration fingerprint mismatch');}
  const pending=files.filter(file=>file.folderMillis>Number(recorded.at(-1)?.created_at??0));
  if(pending.length>1||pending.some(file=>file.sql.some(sql=>!/^\s*ALTER TABLE `agent_outbox` MODIFY COLUMN `run_id` varchar\(36\);\s*$/.test(sql))))throw new Error('Unreviewed pending migrations; refusing mixed rollout');
  const [columns]=await pool.query<RowDataPacket[]>("SELECT IS_NULLABLE FROM information_schema.columns WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='agent_outbox' AND COLUMN_NAME='run_id'");
  if(!columns.length)throw new Error('Missing baseline: apply reviewed migrations through 0020 first');
  const [applied]=await pool.query<RowDataPacket[]>('SELECT MAX(created_at) AS latest FROM __drizzle_migrations');
  if(Number(applied[0].latest)<1790515523800)throw new Error('Baseline migration 0020 is not recorded');
  const [count]=await pool.query<RowDataPacket[]>('SELECT COUNT(*) AS count FROM agent_outbox');
  console.log(JSON.stringify({mode:process.argv.includes('--apply')?'apply':'preview',migration:'0021_agent_configuration_notifications',change:'agent_outbox.run_id allows NULL for configuration notifications; no rows deleted',currentNullable:columns[0].IS_NULLABLE,rows:Number(count[0].count)}));
  if(process.argv.includes('--apply')){
    const directory=resolve('data/backups',`official-service-${Date.now()}`);
    await mkdir(directory,{recursive:true,mode:0o700});
    const [schema]=await pool.query<RowDataPacket[]>('SHOW CREATE TABLE agent_outbox');
    const [rows]=await pool.query<RowDataPacket[]>('SELECT * FROM agent_outbox');
    await writeFile(resolve(directory,'agent-outbox.json'),JSON.stringify({schema,rows},null,2),{flag:'wx',mode:0o600});
    await migrateDatabase(env);
    console.log(JSON.stringify({migration:'0021',status:'APPLIED',backup:directory}));
  }
}finally{await pool.end();}
