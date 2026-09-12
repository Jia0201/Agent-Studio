import { parseEnv } from '../../packages/domain/env';
import { connectDatabase } from '../../packages/database/index';
import { Engine } from './engine';
const env=parseEnv(process.env),{db,pool}=connectDatabase(env),engine=new Engine(db,env);
await engine.start();console.log('AI Studio Worker 已启动');
for(const signal of ['SIGINT','SIGTERM'] as const)process.once(signal,()=>{void engine.close().finally(()=>pool.end()).then(()=>process.exit(0));});
