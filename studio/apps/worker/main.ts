import { parseEnv } from '../../packages/domain/env';
import { connectDatabase } from '../../packages/database/index';
import { Engine } from './engine';
import { AgentEngine } from './agent-engine';
import {consoleDiagnostics,installMysqlDiagnostics} from '../../packages/domain/diagnostics';
const stopDatabaseLogs=installMysqlDiagnostics(consoleDiagnostics);
const env=parseEnv(process.env),{db,pool}=connectDatabase(env,'worker'),engine=new Engine(db,env),agentEngine=new AgentEngine(db,env);
await engine.start();await agentEngine.start();console.log('AI Studio Worker 已启动');
for(const signal of ['SIGINT','SIGTERM'] as const)process.once(signal,()=>{void Promise.all([engine.close(),agentEngine.close()]).finally(()=>pool.end()).finally(stopDatabaseLogs).then(()=>process.exit(0));});
