import { createHash, randomBytes } from 'node:crypto';
import { existsSync, readdirSync, readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { spawn, type ChildProcess } from 'node:child_process';
import type { Env } from '../packages/domain/env';
import {pipeProcessLogs} from './process-logs';

/** Local Python process + remote test storage. No Docker and no database startup. */
export function startLocalAgentRuntime(environment:Env,children:ChildProcess[]):Env {
  if(environment.APP_ENV!=='test'||environment.AGENT_RUNTIME_ENABLED)return environment;
  const directory=resolve('apps/agent-runtime'),python=resolve(directory,'.venv/bin/python');
  if(!existsSync(python))throw new Error('缺少私密运行依赖以外的 Python 虚拟环境，请按 apps/agent-runtime/README.md 安装锁定依赖');
  const digest=createHash('sha256');
  const walk=(path:string)=>{for(const entry of readdirSync(path,{withFileTypes:true}).sort((a,b)=>a.name.localeCompare(b.name))){if(entry.name==='__pycache__')continue;const file=resolve(path,entry.name);if(entry.isDirectory())walk(file);else if(entry.name.endsWith('.py')){digest.update(file.slice(directory.length));digest.update(readFileSync(file));}}};
  walk(resolve(directory,'src'));digest.update(readFileSync(resolve(directory,'pyproject.toml')));
  // This is a source fingerprint for local dev, never represented as a deployed Docker image.
  const env={...environment,AGENT_RUNTIME_ENABLED:true,AGENT_RUNTIME_URL:'http://127.0.0.1:8091',AGENT_RUNTIME_AUTH_KEY:randomBytes(32).toString('hex'),AGENT_CONTROL_PLANE_KEY:randomBytes(32).toString('hex'),AGENT_RUNTIME_IMAGE_DIGEST:`sha256:${digest.digest('hex')}`};
  const redisEnv=Object.fromEntries(Object.entries(environment).filter(([key])=>key.startsWith('REDIS_')).map(([key,value])=>[key,String(value)]));
  const child=spawn(python,['-m','uvicorn','ai_studio_agent_runtime.app:app','--host','127.0.0.1','--port','8091','--log-level','info','--no-access-log'],{cwd:directory,stdio:['inherit','pipe','pipe'],env:{...process.env,...redisEnv,PYTHONUNBUFFERED:'1',PYTHONPATH:resolve(directory,'src'),AGENT_RUNTIME_AUTH_KEY:env.AGENT_RUNTIME_AUTH_KEY,AGENT_RUNTIME_IMAGE_DIGEST:env.AGENT_RUNTIME_IMAGE_DIGEST,AGENT_CONTROL_PLANE_URL:`http://127.0.0.1:${env.APP_PORT}`}});
  // Application middleware logs safe paths/status/timing; raw access URLs may contain query secrets.
  pipeProcessLogs(child,'agentscope');
  children.push(child);
  console.log('本地 AgentScope Python 服务已启动（源码构建；数据库继续使用远程测试配置）。');
  return env;
}
