import { startLocalAgentRuntime } from './local-agent-runtime';
import {localLogDirectory,pipeProcessLogs} from './process-logs';
import { spawn, type ChildProcess } from 'node:child_process';
import { randomUUID, randomBytes, randomInt } from 'node:crypto';
import { readFileSync, existsSync, mkdirSync, readdirSync, writeFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { parse } from 'dotenv';
import { and, eq } from 'drizzle-orm';
import { readMigrationFiles } from 'drizzle-orm/migrator';
import type { RowDataPacket } from 'mysql2';
import { Redis } from 'ioredis';
import { hash, Algorithm } from '@node-rs/argon2';
import { initializeAdmin } from '../apps/api/auth';
import { createDefaultTenantAccount } from '../packages/domain/tenant-defaults';
import * as t from '../packages/database/index';
import { operations, operationLabels, parametersSchema, type DeploymentInput } from '../packages/contracts/index';
import { parseEnv, redisOptions, type Env } from '../packages/domain/env';
import { assertTestExecutionTarget } from '../packages/domain/test-environment';
import { AppError, encrypt, normalizePhone, sha256 } from '../packages/domain/security';
import { applyPublicParameterUpgrade,planPublicParameterUpgrade,rollbackPublicParameterUpgrade,seedPublicProviderCatalog } from '../packages/provider-catalog/database';

export function loadEnvironment(test=false): Env {
  const selected=process.env.AI_STUDIO_ENV_FILE?.trim()||(test?'.env.test':'.env.local');
  const path=resolve(selected);
  if(!existsSync(path))throw new Error(`缺少私密配置文件：${selected}；请参照 config/env 中对应模板配置`);
  const values={...process.env,...parse(readFileSync(path))};
  const e=parseEnv(values);
  if(test&&e.APP_ENV!=='test')throw new Error('测试命令只允许 APP_ENV=test');
  if(test)assertTestExecutionTarget(e,{explicitFile:process.env.AI_STUDIO_ENV_FILE,remoteConfirmation:values.AI_STUDIO_TEST_REMOTE_CONFIRM,plaintextConfirmation:process.env.AI_STUDIO_TEST_PLAINTEXT_CONFIRM});
  return e;
}
export const testPhone=()=>`199${String(randomInt(10000000,100000000))}`;
export const testPassword=()=>`T-${randomBytes(24).toString('base64url')}`;
/** 仅恢复本次未发布 0003 的 MySQL 隐式提交中断；不删除表、记录或现有字段。 */
export async function repairStorageMigration(e:Env){
  if(e.APP_ENV==='production'||(e.APP_ENV==='test'&&e.TEST_DATABASE_CONFIRMED!==e.MYSQL_DATABASE))throw new Error('迁移恢复目标不是已确认的开发或测试环境');
  const migrations=readMigrationFiles({migrationsFolder:resolve('packages/database/migrations')}),migration=migrations[3];
  if(!migration||migration.folderMillis!==1788879746445||migration.sql.some(s=>/ON UPDATE CURRENT_TIMESTAMP\s*;/.test(s)))throw new Error('测试迁移恢复需要已修正的 0003 时间精度定义');
  const {pool}=t.connectDatabase(e),connection=await pool.getConnection();
  try{
    const [locks]=await connection.query<RowDataPacket[]>('SELECT GET_LOCK(?,10) AS acquired',[`ai-studio:migration:${e.MYSQL_DATABASE}`]);if(Number(locks[0].acquired)!==1)throw new Error('测试迁移恢复未取得专用迁移锁');
    const [recorded]=await connection.query<RowDataPacket[]>('SELECT created_at FROM __drizzle_migrations ORDER BY created_at DESC LIMIT 1');
    if(Number(recorded[0]?.created_at)>=migration.folderMillis){console.log('迁移已完成，无需恢复。');return;}
    if(Number(recorded[0]?.created_at)!==migrations[2].folderMillis)throw new Error('测试迁移恢复的前置版本不匹配');
    for(const statement of migration.sql){
      const s=statement.trim();if(!s)continue;
      const table=s.match(/^CREATE TABLE `(business_sessions)`/),column=s.match(/^ALTER TABLE `(artifacts)` ADD `([a-z_]+)` ([a-z]+(?:\(\d+\))?)/),index=s.match(/^(?:ALTER TABLE `(artifacts)` ADD CONSTRAINT `([a-z_]+)` UNIQUE|CREATE INDEX `([a-z_]+)` ON `(business_sessions|artifacts)`)/);
      if(table){const [rows]=await connection.query<RowDataPacket[]>('SELECT COLUMN_NAME,COLUMN_TYPE FROM information_schema.columns WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME=?',['business_sessions']);if(rows.length){const expected={id:'varchar(36)',workspace_id:'varchar(36)',account_id:'varchar(36)',kind:'varchar(16)',created_at:'timestamp(3)'};if(Object.entries(expected).some(([name,type])=>!rows.some(r=>r.COLUMN_NAME===name&&r.COLUMN_TYPE===type)))throw new Error('测试迁移恢复发现已有业务会话结构不匹配');continue;}}
      else if(column){const [rows]=await connection.query<RowDataPacket[]>('SELECT COLUMN_TYPE FROM information_schema.columns WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME=? AND COLUMN_NAME=?',[column[1],column[2]]);if(rows.length){if(rows[0].COLUMN_TYPE!==column[3])throw new Error('测试迁移恢复发现已有资产字段类型不匹配');continue;}}
      else if(index){const tableName=index[1]??index[4],indexName=index[2]??index[3];const [rows]=await connection.query<RowDataPacket[]>('SELECT COLUMN_NAME FROM information_schema.statistics WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME=? AND INDEX_NAME=? ORDER BY SEQ_IN_INDEX',[tableName,indexName]);if(rows.length){const expected=[...s.matchAll(/`([a-z_]+)`/g)].map(m=>m[1]).slice(2);if(rows.map(r=>r.COLUMN_NAME).join(',')!==expected.join(','))throw new Error('测试迁移恢复发现已有索引不匹配');continue;}}
      else throw new Error('测试迁移恢复发现不在允许范围的语句');
      await connection.query(s);
    }
    await connection.query('INSERT INTO __drizzle_migrations (hash,created_at) VALUES (?,?)',[migration.hash,migration.folderMillis]);
    console.log('0003 部分迁移已定向恢复；已有数据和字段已保留。');
  }finally{await connection.query('SELECT RELEASE_LOCK(?)',[`ai-studio:migration:${e.MYSQL_DATABASE}`]).catch(()=>{});connection.release();await pool.end();}
  await t.migrateDatabase(e);
}
export async function seedCatalog(db:t.Database,e:Env,workspaceId:string,baseUrl='http://127.0.0.1:4319/v1') {
  if(e.APP_ENV!=='test'||!e.MOCK_PROVIDER_ENABLED)throw new Error('Mock 种子只允许在明确启用 Mock 的测试环境');
  const [existing]=await db.select().from(t.providers).where(and(eq(t.providers.workspaceId,workspaceId),eq(t.providers.name,'本地 Mock 测试厂商')));
  if(existing){const credentials=await db.select().from(t.credentials).where(eq(t.credentials.providerId,existing.id));const deployments=await db.select().from(t.deployments).where(eq(t.deployments.providerId,existing.id));return {providerId:existing.id,credentials,deployments};}
  const providerId=randomUUID();
  await db.transaction(async tx=>{
    await tx.insert(t.providers).values({id:providerId,workspaceId,name:'本地 Mock 测试厂商',protocol:'mock',baseUrl});
    const keys=[randomUUID(),randomUUID()];
    for(const [i,id] of keys.entries())await tx.insert(t.credentials).values({id,workspaceId,providerId,alias:`测试凭据 ${i?'B':'A'}`,ciphertext:encrypt(`mock-only-${workspaceId}-${i?'B':'A'}`,e.CREDENTIAL_ENCRYPTION_KEY),mask:`•••• ${i?'B':'A'}`});
    for(const operation of operations)for(const side of operation==='chat'?['A','B']:['A']){
      const id=randomUUID(),parameters:DeploymentInput['parameters']=operation==='chat'?{temperature:side==='A'?0.2:0.8}:operation==='tts'?{response_format:'wav',voice:'alloy'}:operation==='video'?{seconds:'4'}:operation==='embedding'?{dimensions:3}:operation==='rerank'?{top_n:2}:operation==='image'?{n:2}:{};
      const config:DeploymentInput={name:`Mock ${operationLabels[operation]} ${side}`,providerId,credentialId:keys[side==='A'?0:1],model:operation==='video'?'mock-video':`mock-${operation}`,capabilities:{operations:[operation],vision:operation==='chat',cancel:operation==='chat',parameters:Object.keys(parametersSchema.shape) as (keyof DeploymentInput['parameters'])[]},parameters,endpointConfig:{}};
      await tx.insert(t.deployments).values({id,workspaceId,providerId,credentialId:config.credentialId,name:config.name,version:1,config});
      await tx.insert(t.deploymentVersions).values({id:randomUUID(),workspaceId,deploymentId:id,version:1,config});
    }
  });
  return {providerId,credentials:await db.select().from(t.credentials).where(eq(t.credentials.providerId,providerId)),deployments:await db.select().from(t.deployments).where(eq(t.deployments.providerId,providerId))};
}
export async function seedTestData(e:Env) {
  if(e.APP_ENV!=='test'||!e.ADMIN_PHONE||!e.ADMIN_INITIAL_PASSWORD)throw new Error('测试种子需要 APP_ENV、ADMIN_PHONE、ADMIN_INITIAL_PASSWORD');
  const {db,pool}=t.connectDatabase(e);
  try{
    await seedPublicProviderCatalog(db);
    const phone=normalizePhone(e.ADMIN_PHONE);const [user]=await db.select().from(t.users).where(eq(t.users.phone,phone));
    const primary=user?(await db.select().from(t.memberships).where(eq(t.memberships.userId,user.id)))[0]:await initializeAdmin(db,phone,e.ADMIN_INITIAL_PASSWORD,'测试工作空间 A');
    if(!primary)throw new Error('测试管理员缺少工作空间，请检查专用测试数据');
    await seedCatalog(db,e,primary.workspaceId);
    const [secondary]=await db.select().from(t.workspaces).where(eq(t.workspaces.name,`测试工作空间 B ${primary.workspaceId}`));
    if(!secondary){const b=await initializeAdmin(db,testPhone(),testPassword(),`测试工作空间 B ${primary.workspaceId}`);await seedCatalog(db,e,b.workspaceId);}
    const members=await db.select().from(t.memberships).where(and(eq(t.memberships.workspaceId,primary.workspaceId),eq(t.memberships.role,'member')));
    if(!members.length){const id=randomUUID();await db.transaction(async tx=>{await tx.insert(t.users).values({id,phone:testPhone(),passwordHash:await hash(testPassword(),{algorithm:Algorithm.Argon2id,memoryCost:19456,timeCost:2,parallelism:1})});await tx.insert(t.memberships).values({id:randomUUID(),userId:id,workspaceId:primary.workspaceId,role:'member'});});}
    return {workspaceId:primary.workspaceId};
  }finally{await pool.end();}
}
async function check(e:Env){
  const {pool}=t.connectDatabase(e),redis=new Redis({...redisOptions(e),lazyConnect:true});redis.on('error',()=>{});
  try{await redis.connect();await Promise.all([pool.query('SELECT 1'),redis.ping()]);console.log('环境校验通过：MySQL、Redis 可连接；配置隔离通过。');}finally{redis.disconnect();await pool.end();}
}
function command(command:string,args:string[],e:Env|undefined,children?:ChildProcess[]){
  const env=e?{...process.env,...Object.fromEntries(Object.entries(e).filter(([,v])=>v!==undefined).map(([k,v])=>[k,String(v)]))}:process.env;
  const component=args.includes('apps/api/main.ts')?'api':args.includes('apps/worker/main.ts')?'worker':args.includes('vite')?'web':null;
  const child=spawn(command,args,{cwd:resolve('.'),env,stdio:component?['inherit','pipe','pipe']:'inherit'});if(component)pipeProcessLogs(child,component);children?.push(child);return child;
}
async function runStack(e:Env,test:boolean){
  localLogDirectory();
  const children:ChildProcess[]=[];let closed=false;let mock:Awaited<ReturnType<typeof import('../tests/fixtures/mock-provider')['startMockProvider']>>|undefined;
  const stop=()=>{if(closed)return;closed=true;for(const child of children)child.kill('SIGTERM');void mock?.close();};
  process.once('SIGINT',stop);process.once('SIGTERM',stop);
  if(test){await t.migrateDatabase(e);await seedTestData(e);mock=await(await import('../tests/fixtures/mock-provider')).startMockProvider(4319);}
  if(!test)e=startLocalAgentRuntime(e,children);
  if(process.argv.includes('--official-service-cutover')){
    if(e.APP_ENV!=='test'||!e.AGENT_RUNTIME_URL)throw new Error('测试切换要求本地官方服务与远程测试配置');
    const deadline=Date.now()+30000;let ready=false;
    while(Date.now()<deadline){try{ready=(await fetch(new URL('/health/ready',e.AGENT_RUNTIME_URL),{signal:AbortSignal.timeout(3000)})).ok;}catch{ready=false;}if(ready)break;await new Promise(resolve=>setTimeout(resolve,200));}
    if(!ready){stop();throw new Error('OFFICIAL_SERVICE_NOT_READY');}
    const applicationIds=process.argv.filter(argument=>argument.startsWith('--cutover-application=')).map(argument=>argument.slice('--cutover-application='.length));
    try{await(await import('./cutover-agent-service')).cutoverAgentService(e,applicationIds);}catch(error){stop();throw error;}
  }
  command('pnpm',['exec','tsx','apps/api/main.ts'],e,children);command('pnpm',['exec','tsx','apps/worker/main.ts'],e,children);
  command('pnpm',['exec','vite','--config','apps/web/vite.config.ts','--host','127.0.0.1','--port',new URL(e.WEB_ORIGIN).port||'5173'],e,children);
  await Promise.all(children.map(child=>new Promise<void>(resolveChild=>{child.once('exit',code=>{if(code&&!closed)process.exitCode=code;stop();resolveChild();});child.once('error',()=>{process.exitCode=1;stop();resolveChild();});})));
}
async function main(){
  const action=process.argv[2]??'check',test=['integration','seed-test','test-stack','regression'].includes(action)||process.argv.includes('--test');
  const e=loadEnvironment(test);
  if(action==='regression'){
    const stamp=new Date().toISOString().replace(/[:.]/g,'-'),manifestPath=resolve('output/verification',`regression-${stamp}.json`);
    const fingerprint=()=>{const paths:string[]=[];const walk=(directory:string)=>{for(const entry of readdirSync(directory,{withFileTypes:true})){const path=`${directory}/${entry.name}`;if(entry.isDirectory())walk(path);else paths.push(path);}};for(const directory of ['apps','packages','tests'])walk(directory);paths.push('scripts/cli.ts','scripts/performance.ts','pnpm-lock.yaml','playwright.config.ts','vitest.config.ts');return paths.sort().map(path=>({path,sha256:sha256(readFileSync(path))}));};
    const manifest={startedAt:new Date().toISOString(),finishedAt:null as string|null,state:'RUNNING',conditions:'串行执行，每项独立进程，Playwright retries=0；仅本地Mock与获准测试服务，不执行Live',before:fingerprint(),after:[] as ReturnType<typeof fingerprint>,runs:[] as {suite:string;round:number;command:string;startedAt:string;finishedAt:string;exitCode:number;report:string}[]};
    mkdirSync(resolve('output/verification'),{recursive:true});writeFileSync(manifestPath,JSON.stringify(manifest,null,2)+'\n',{mode:0o600,flag:'wx'});
    let stopRequested=false;const stop=()=>{stopRequested=true;};process.on('SIGTERM',stop);process.on('SIGINT',stop);
    try{for(const suite of ['unit','contract','integration','e2e'])for(let round=1;round<=3;round++){
      if(stopRequested||JSON.stringify(manifest.before)!==JSON.stringify(fingerprint())){manifest.state=stopRequested?'INTERRUPTED':'SOURCE_CHANGED';process.exitCode=1;return;}
      const id=`final-${stamp}-r${round}`,report=suite==='e2e'?`output/playwright/${id}/results.json`:suite==='integration'?`output/integration/${id}/results.json`:`output/vitest/${suite}-${id}.json`;
      process.env.TEST_REPORT_FILE=resolve(report);process.env.STUDIO_TEST_OUTPUT=resolve('output/integration',id);process.env.STUDIO_E2E_RUN=id;
      const args=suite==='e2e'?['exec','playwright','test']:suite==='integration'?['exec','vitest','run','--config','tests/integration/vitest.config.ts']:['exec','vitest','run',`tests/${suite}`];
      const startedAt=new Date().toISOString(),child=command('pnpm',args,e),exitCode=await new Promise<number>(resolveExit=>child.once('exit',code=>resolveExit(code??1)));
      manifest.runs.push({suite,round,command:`pnpm ${args.join(' ')}`,startedAt,finishedAt:new Date().toISOString(),exitCode,report});writeFileSync(manifestPath,JSON.stringify(manifest,null,2)+'\n',{mode:0o600});if(exitCode!==0){manifest.state='FAIL';process.exitCode=exitCode;return;}
    }manifest.state='PASS';}finally{process.off('SIGTERM',stop);process.off('SIGINT',stop);manifest.finishedAt=new Date().toISOString();manifest.after=fingerprint();if(JSON.stringify(manifest.before)!==JSON.stringify(manifest.after)){manifest.state='SOURCE_CHANGED';process.exitCode=1;}writeFileSync(manifestPath,JSON.stringify(manifest,null,2)+'\n',{mode:0o600});console.log(`连续回归 ${manifest.state}；独立证据索引：${manifestPath}`);}
    return;
  }
  if(action==='check')return check(e);
  if(action==='migrate'){await t.migrateDatabase(e);console.log('数据库迁移完成。');return;}
  if(action==='catalog-seed'){const {db,pool}=t.connectDatabase(e);try{const result=await seedPublicProviderCatalog(db);console.log(result.created?`公共目录 ${result.revision} 已写入并发布。`:`公共目录 ${result.revision} 已存在，未覆盖。`);}finally{await pool.end();}return;}
  if(action==='catalog-upgrade-preview'){const {db,pool}=t.connectDatabase(e);try{const plan=await planPublicParameterUpgrade(db);console.log(JSON.stringify({revision:plan.revision,count:plan.items.length,items:plan.items.map(item=>({deploymentId:item.deploymentId,catalogModelId:item.catalogModelId,fromDeploymentVersion:item.fromDeploymentVersion,toDeploymentVersion:item.toDeploymentVersion,droppedParameters:item.droppedParameters}))},null,2));}finally{await pool.end();}return;}
  if(action==='catalog-upgrade-apply'){const {db,pool}=t.connectDatabase(e);try{console.log(JSON.stringify(await applyPublicParameterUpgrade(db),null,2));}finally{await pool.end();}return;}
  if(action==='catalog-upgrade-rollback'){const recordId=process.argv[3];if(!recordId||recordId.startsWith('--'))throw new Error('缺少公共模型升级记录 ID');const {db,pool}=t.connectDatabase(e);try{console.log(JSON.stringify(await rollbackPublicParameterUpgrade(db,recordId),null,2));}finally{await pool.end();}return;}
  if(action==='repair-storage-migration'){await repairStorageMigration(e);console.log('存储迁移恢复与后续迁移完成。');return;}
  if(action==='seed-test'){await seedTestData(e);console.log('专用测试种子初始化完成；没有清理已有数据。');return;}
  if(action==='admin'){if(!e.ADMIN_PHONE||!e.ADMIN_INITIAL_PASSWORD)throw new Error('管理员初始化需要 ADMIN_PHONE、ADMIN_INITIAL_PASSWORD');if(e.ADMIN_INITIAL_PASSWORD.length<12||e.ADMIN_INITIAL_PASSWORD.length>128)throw new Error('初始化密码必须为 12–128 个字符');const {db,pool}=t.connectDatabase(e);try{await createDefaultTenantAccount(db,normalizePhone(e.ADMIN_PHONE),await hash(e.ADMIN_INITIAL_PASSWORD,{algorithm:Algorithm.Argon2id,memoryCost:19456,timeCost:2,parallelism:1}),'admin',{initialize:true});console.log('管理员已加入默认租户和默认空间；已有账号不会重置。');}finally{await pool.end();}return;}
  if(action==='dev-test'){if(e.APP_ENV!=='test')throw new Error('dev-test 只允许远程测试配置');return runStack(e,false);}
  if(action==='dev-api'||action==='dev-worker'){command('pnpm',['exec','tsx',action==='dev-api'?'apps/api/main.ts':'apps/worker/main.ts'],e);return;}
  if(action==='dev'||action==='test-stack')return runStack(e,test);
  if(action==='integration'){const directory=resolve('output/integration',new Date().toISOString().replace(/[:.]/g,'-'));mkdirSync(directory,{recursive:true});process.env.STUDIO_TEST_OUTPUT=directory;const child=command('pnpm',['exec','vitest','run','--config','tests/integration/vitest.config.ts'],e);process.exitCode=await new Promise<number>(resolveExit=>child.once('exit',code=>resolveExit(code??1)));return;}
  if(action==='backup'||action==='restore-verify'){const ops=await import('./ops');if(action==='backup')await ops.runBackup(e);else {if(!process.argv[3]||process.argv[3].startsWith('--'))throw new Error('缺少私密备份目录参数');await ops.runRestoreVerify(e,process.argv[3]);}return;}
  throw new Error('未知命令；支持 check、migrate、catalog-seed、catalog-upgrade-preview、catalog-upgrade-apply、catalog-upgrade-rollback、seed-test、admin、dev、test-stack、integration、backup、restore-verify');
}
if(process.argv[1]&&resolve(process.argv[1])===fileURLToPath(import.meta.url))main().catch(error=>{console.error(error instanceof AppError&&error.code==='BACKUP_COVERAGE_INCOMPLETE'?error.message:error instanceof Error&&/^(缺少私密|环境配置|环境隔离|测试|管理员|未知命令|初始化密码|账号已存在)/.test(error.message)?error.message:'命令失败；请检查配置与服务连接，秘密不会输出。');process.exitCode=1;});
