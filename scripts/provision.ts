import { Redis } from 'ioredis';
import { connectDatabase } from '../packages/database/index';
import { redisOptions, type Env } from '../packages/domain/env';
import { loadEnvironment } from './cli';

async function check(name:string,env:Env){
  const {pool}=connectDatabase(env),redis=new Redis({...redisOptions(env),lazyConnect:true});redis.on('error',()=>{});
  try{await redis.connect();await Promise.all([pool.query('SELECT 1'),redis.ping()]);console.log(`${name}数据连接校验通过。`);}finally{redis.disconnect();await pool.end();}
}

const development=loadEnvironment(false),test=loadEnvironment(true);
const sameDatabase=development.MYSQL_HOST===test.MYSQL_HOST&&development.MYSQL_PORT===test.MYSQL_PORT&&development.MYSQL_DATABASE===test.MYSQL_DATABASE;
const sameRedis=development.REDIS_HOST===test.REDIS_HOST&&development.REDIS_PORT===test.REDIS_PORT&&development.REDIS_DB===test.REDIS_DB&&development.REDIS_KEY_PREFIX===test.REDIS_KEY_PREFIX;
if(sameDatabase||sameRedis)throw new Error('开发与服务器测试数据目标未隔离，拒绝继续');
await check('开发环境',development);
await check('服务器测试环境',test);
