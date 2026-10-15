import mysql, { type PoolOptions } from 'mysql2/promise';
import { drizzle } from 'drizzle-orm/mysql2';
import { migrate } from 'drizzle-orm/mysql2/migrator';
import { resolve } from 'node:path';
import { createHash } from 'node:crypto';
import { tlsOptions, type Env } from '../domain/env';
import * as schema from './schema';
import {consoleDiagnostics,diagnosticContext,safeErrorDetails} from '../domain/diagnostics';
import {resilientPool} from './resilience';
export type DatabasePoolRole = 'api' | 'worker' | 'default';
/** Pools are per process, not per request. Role overrides share the legacy fallback. */
export function databasePoolOptions(e:Env,role:DatabasePoolRole='default'):PoolOptions {
  const connectionLimit=(role==='api'?e.MYSQL_API_CONNECTION_LIMIT:role==='worker'?e.MYSQL_WORKER_CONNECTION_LIMIT:undefined)??e.MYSQL_CONNECTION_LIMIT;
  return {host:e.MYSQL_HOST,port:e.MYSQL_PORT,user:e.MYSQL_USER,password:e.MYSQL_PASSWORD,database:e.MYSQL_DATABASE,ssl:tlsOptions(e.MYSQL_TLS_MODE,e.MYSQL_TLS_CA_FILE,e.MYSQL_TLS_SERVERNAME),connectionLimit,maxIdle:Math.max(0,connectionLimit-1),idleTimeout:30000,gracefulEnd:true,queueLimit:100,waitForConnections:true,enableKeepAlive:true,keepAliveInitialDelay:1000,connectTimeout:5000,timezone:'Z',supportBigNumbers:true,bigNumberStrings:true,multipleStatements:false,charset:'utf8mb4'};
}
export function connectDatabase(e:Env,role:DatabasePoolRole='default'){const pool=resilientPool(mysql.createPool(databasePoolOptions(e,role)),{queryTimeoutMs:role==='default'?60000:10000,acquireTimeoutMs:6000});
  if(role!=='default'){
    const log=(event:string,connection?:{threadId?:number},error?:unknown)=>{
      if(!error&&process.env.STUDIO_DB_TRACE!=='true')return;
      // Socket callbacks retain the context of the connection creator, not its latest borrower.
      // Only synchronous acquire/enqueue callbacks can safely carry the calling request identity.
      const context=event==='mysql.connection.acquired'||event==='mysql.connection.queued'?diagnosticContext.getStore():undefined,logger=context?.log??consoleDiagnostics;
      const details={event,role,...(context?.requestId?{requestId:context.requestId}:{}),connectionId:connection?.threadId,...(error?{error:safeErrorDetails(error)}:{})};
      logger[error?'error':'info'](details,'数据库连接池');
    };
    pool.pool.on('connection',connection=>{log('mysql.connection.created',connection);connection.on('error',error=>log('mysql.connection.failed',connection,error));});
    pool.pool.on('acquire',connection=>log('mysql.connection.acquired',connection));
    pool.pool.on('release',connection=>log('mysql.connection.released',connection));
    pool.pool.on('enqueue',()=>log('mysql.connection.queued'));
  }
  // timezone:Z 只控制驱动转换；连接会话也必须 UTC，不修改共享服务器全局设置。
  // Session-only safety net: if a dead client's TCP close is lost, MySQL still releases it.
  pool.pool.on('connection',connection=>{connection.query(`SET SESSION time_zone = '+00:00'${role==='default'?'':', wait_timeout = 120'}`,error=>{if(error)connection.destroy();});});
  const db=drizzle({client:pool,schema,mode:'default'});return {db,pool};}
export type Database=ReturnType<typeof connectDatabase>['db'];
export type Transaction=Parameters<Parameters<Database['transaction']>[0]>[0];
export async function migrateDatabase(e:Env){
  const {pool}=connectDatabase(e);
  let connection:mysql.PoolConnection|undefined;
  const lock=`studio:migration:${createHash('sha256').update(e.MYSQL_DATABASE).digest('hex').slice(0,40)}`;
  let acquired=false;
  try{
    connection=await pool.getConnection();
    const [rows]=await connection.query<mysql.RowDataPacket[]>('SELECT GET_LOCK(?,10) AS acquired',[lock]);
    acquired=Number(rows[0]?.acquired)===1;
    if(!acquired)throw new Error('未取得迁移锁，请等待当前迁移完成后重试');
    // 在持锁连接上执行，连接池上限为 1 时也不会等待自身占用的连接。
    const db=drizzle({client:connection,schema,mode:'default'});
    await migrate(db,{migrationsFolder:resolve('packages/database/migrations')});
  }finally{
    if(acquired&&connection)await connection.query('SELECT RELEASE_LOCK(?)',[lock]).catch(()=>undefined);
    connection?.release();await pool.end();
  }
}
export * from './schema';
