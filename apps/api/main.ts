import { parseEnv } from '../../packages/domain/env';
import { createApp } from './server';
const env=parseEnv(process.env),{app}=await createApp(env);await app.listen({host:env.APP_HOST,port:env.APP_PORT});
for(const signal of ['SIGINT','SIGTERM'] as const)process.once(signal,()=>{void app.close().then(()=>process.exit(0));});
