import { describe, expect, it, vi } from 'vitest';
import {EventEmitter} from 'node:events';
import { parseEnv } from '../../packages/domain/env';
import { connectDatabase, databasePoolOptions } from '../../packages/database';
import {diagnosticContext} from '../../packages/domain/diagnostics';

const validEnv = {
  APP_ENV:'test', WEB_ORIGIN:'http://127.0.0.1:5173', MYSQL_HOST:'127.0.0.1', MYSQL_PORT:'3306',
  MYSQL_USER:'fixture', MYSQL_PASSWORD:'fixture-only', MYSQL_DATABASE:'fixture_pool_test', MYSQL_TLS_MODE:'disabled',
  REDIS_HOST:'127.0.0.1', REDIS_PORT:'6379', REDIS_DB:'9', REDIS_KEY_PREFIX:'ai-studio:test:pool', REDIS_TLS_MODE:'disabled',
  CREDENTIAL_ENCRYPTION_KEY:'ab'.repeat(32), SESSION_TOKEN_PEPPER:'p'.repeat(32), CAPTCHA_HMAC_KEY:'c'.repeat(32),
  ASSET_DIRECTORY:'/tmp/ai-studio-pool-unit', TEST_DATABASE_CONFIRMED:'fixture_pool_test',
};

describe('MySQL 连接池预算', () => {
  it('连接复用后的 socket 事件不冒用创建连接时的请求 ID', async () => {
    vi.stubEnv('STUDIO_DB_TRACE','true');
    const output=vi.spyOn(console,'log').mockImplementation(()=>{});
    const {pool}=connectDatabase(parseEnv(validEnv),'api');
    const log={info:vi.fn(),warn:vi.fn(),error:vi.fn()};
    const connection=Object.assign(new EventEmitter(),{threadId:42,query:(_sql:string,done:(error?:Error)=>void)=>done(),destroy:vi.fn()});
    try{
      diagnosticContext.run({requestId:'old-request',log},()=>pool.pool.emit('connection',connection));
      diagnosticContext.run({requestId:'current-request',log},()=>pool.pool.emit('acquire',connection));
      expect(log.info).toHaveBeenCalledWith(expect.objectContaining({requestId:'current-request',event:'mysql.connection.acquired'}),expect.any(String));
      log.info.mockClear();
      diagnosticContext.run({requestId:'old-request',log},()=>{pool.pool.emit('release',connection);connection.emit('error',Object.assign(new Error('private-value'),{code:'ETIMEDOUT'}));});
      expect(log.info).not.toHaveBeenCalled();expect(log.error).not.toHaveBeenCalled();
      const lines=output.mock.calls.map(([line])=>String(line)).join('\n');
      expect(lines).toContain('ETIMEDOUT');expect(lines).not.toMatch(/old-request|private-value/);
    }finally{await pool.end();output.mockRestore();vi.unstubAllEnvs();}
  });
  it('未显式配置时允许并行查询，不再默认全进程单连接', () => {
    expect(parseEnv(validEnv).MYSQL_CONNECTION_LIMIT).toBe(4);
  });
  it('API 与 Worker 分配独立上限，其他脚本保留通用预算', () => {
    const env=parseEnv({...validEnv,MYSQL_CONNECTION_LIMIT:'1',MYSQL_API_CONNECTION_LIMIT:'12',MYSQL_WORKER_CONNECTION_LIMIT:'4'});
    expect(databasePoolOptions(env,'api').connectionLimit).toBe(12);
    expect(databasePoolOptions(env,'worker').connectionLimit).toBe(4);
    expect(databasePoolOptions(env).connectionLimit).toBe(1);
  });
  it('保留已有通用配置，包括显式单连接；空的专用项继承通用值', () => {
    for(const limit of ['1','6']){
      const env=parseEnv({...validEnv,MYSQL_CONNECTION_LIMIT:limit,MYSQL_API_CONNECTION_LIMIT:'',MYSQL_WORKER_CONNECTION_LIMIT:''});
      for(const role of ['api','worker','default'] as const)expect(databasePoolOptions(env,role).connectionLimit).toBe(Number(limit));
    }
    expect(parseEnv({...validEnv,MYSQL_CONNECTION_LIMIT:''}).MYSQL_CONNECTION_LIMIT).toBe(4);
  });
  it('复用有界连接池，保留 UTC、大整数与禁止多语句的约束', () => {
    expect(databasePoolOptions(parseEnv(validEnv),'api')).toMatchObject({connectionLimit:4,maxIdle:3,idleTimeout:30000,gracefulEnd:true,queueLimit:100,waitForConnections:true,enableKeepAlive:true,keepAliveInitialDelay:1000,connectTimeout:5000,timezone:'Z',supportBigNumbers:true,bigNumberStrings:true,multipleStatements:false});
  });
  it.each(['MYSQL_CONNECTION_LIMIT','MYSQL_API_CONNECTION_LIMIT','MYSQL_WORKER_CONNECTION_LIMIT'])('%s 拒绝无界、负数、非整数和超预算值',key=>{
    for(const value of ['0','-1','1.5','21','NaN'])expect(()=>parseEnv({...validEnv,[key]:value})).toThrow(key);
    expect(parseEnv({...validEnv,[key]:'20'})[key as 'MYSQL_CONNECTION_LIMIT']).toBe(20);
  });
});
