import mysql from 'mysql2/promise';
import { drizzle } from 'drizzle-orm/mysql2';
import { migrate } from 'drizzle-orm/mysql2/migrator';
import { resolve } from 'node:path';
import { tlsOptions, type Env } from '../domain/env';
import * as schema from './schema';
export function connectDatabase(e:Env){const pool=mysql.createPool({host:e.MYSQL_HOST,port:e.MYSQL_PORT,user:e.MYSQL_USER,password:e.MYSQL_PASSWORD,database:e.MYSQL_DATABASE,ssl:tlsOptions(e.MYSQL_TLS_MODE,e.MYSQL_TLS_CA_FILE,e.MYSQL_TLS_SERVERNAME),connectionLimit:e.MYSQL_CONNECTION_LIMIT,connectTimeout:5000,timezone:'Z',supportBigNumbers:true,bigNumberStrings:true,multipleStatements:false,charset:'utf8mb4'});
  // timezone:Z 只控制驱动转换；连接会话也必须 UTC，不修改共享服务器全局设置。
  pool.pool.on('connection',connection=>{connection.query("SET SESSION time_zone = '+00:00'",error=>{if(error)connection.destroy();});});
  const db=drizzle({client:pool,schema,mode:'default'});return {db,pool};}
export type Database=ReturnType<typeof connectDatabase>['db'];
export type Transaction=Parameters<Parameters<Database['transaction']>[0]>[0];
export async function migrateDatabase(e:Env){const {db,pool}=connectDatabase(e);try{await migrate(db,{migrationsFolder:resolve('packages/database/migrations')});}finally{await pool.end();}}
export * from './schema';
