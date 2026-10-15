import { z } from 'zod';
import { readFileSync } from 'node:fs';

const nonempty = z.string().min(1);
const bool = z.enum(['true','false']).default('false').transform(x=>x==='true');
const local = (host: string) => ['localhost','127.0.0.1','::1'].includes(host);
const optionalAgent = <T extends z.ZodType>(value: T) => z.preprocess(input => input === '' ? undefined : input, value.optional());
const connectionLimit = z.coerce.number().int().min(1).max(20);
const schema = z.object({
  APP_ENV:z.enum(['development','test','production']), APP_HOST:z.string().default('127.0.0.1'), APP_PORT:z.coerce.number().int().default(3000), WEB_ORIGIN:z.url(),
  MYSQL_HOST:nonempty, MYSQL_PORT:z.coerce.number().int().min(1).max(65535), MYSQL_USER:nonempty, MYSQL_PASSWORD:nonempty,
  MYSQL_DATABASE:z.string().regex(/^[a-zA-Z0-9_]{1,64}$/), MYSQL_CONNECTION_LIMIT:z.preprocess(input => input === '' ? undefined : input, connectionLimit.default(4)),
  MYSQL_API_CONNECTION_LIMIT:z.preprocess(input => input === '' ? undefined : input, connectionLimit.optional()), MYSQL_WORKER_CONNECTION_LIMIT:z.preprocess(input => input === '' ? undefined : input, connectionLimit.optional()),
  MYSQL_TLS_MODE:z.enum(['required','disabled']), MYSQL_TLS_CA_FILE:z.string().optional(), MYSQL_TLS_SERVERNAME:z.string().optional(),
  REDIS_HOST:nonempty, REDIS_PORT:z.coerce.number().int().min(1).max(65535), REDIS_USERNAME:z.string().optional(), REDIS_PASSWORD:z.string().default(''),
  REDIS_DB:z.coerce.number().int().min(5).max(10), REDIS_KEY_PREFIX:z.string().regex(/^ai-studio:(dev|test|prod)(:[a-zA-Z0-9_-]+)?$/),
  REDIS_TLS_MODE:z.enum(['required','disabled']), REDIS_TLS_CA_FILE:z.string().optional(), REDIS_TLS_SERVERNAME:z.string().optional(),
  CREDENTIAL_ENCRYPTION_KEY:z.string().regex(/^[a-fA-F0-9]{64}$/), SESSION_TOKEN_PEPPER:z.string().min(32), CAPTCHA_HMAC_KEY:z.string().min(32),
  ASSET_DIRECTORY:nonempty, TEST_DATABASE_CONFIRMED:z.string().optional(), TEST_CAPTCHA_ENABLED:bool, MOCK_PROVIDER_ENABLED:bool,
  ADMIN_PHONE:z.string().optional(), ADMIN_INITIAL_PASSWORD:z.string().optional(), LIVE_TEST_ENABLED:bool,
  ALLOW_REMOTE_PLAINTEXT:bool,
  AGENT_RUNTIME_ENABLED:bool, AGENT_RUNTIME_URL:optionalAgent(z.url()),
  AGENT_RUNTIME_AUTH_KEY:optionalAgent(z.string().min(32)), AGENT_CONTROL_PLANE_KEY:optionalAgent(z.string().min(32)),
  AGENT_RUNTIME_IMAGE_DIGEST:optionalAgent(z.string().regex(/^sha256:[a-f0-9]{64}$/)),
  SKILL_SANDBOX_URL:optionalAgent(z.url()), SKILL_SANDBOX_AUTH_KEY:optionalAgent(z.string().min(32)),
  MINIO_ENDPOINT:z.string().optional(),MINIO_ACCESS_KEY:z.string().optional(),MINIO_SECRET_KEY:z.string().optional(),
  MINIO_BUCKET:z.literal('studio').default('studio'),MINIO_REGION:z.string().default('us-east-1'),
  MINIO_ALLOW_HTTP:bool,MINIO_TEST_WRITE_ENABLED:bool,ASSET_MAX_BYTES:z.coerce.number().int().min(1024).max(1024*1024*1024).default(256*1024*1024),
  ASSET_ACCOUNT_MAX_BYTES:z.coerce.number().int().min(1024).max(Number.MAX_SAFE_INTEGER).default(10*1024*1024*1024),
});
export type Env=z.infer<typeof schema>;
export function parseEnv(input:Record<string,unknown>): Env {
  const p=schema.safeParse(input);
  if(!p.success) throw new Error('环境配置无效：'+[...new Set(p.error.issues.map(i=>i.path.join('.')))].join('、'));
  const e=p.data, invalid:string[]=[];
  const approvedPlaintext=e.ALLOW_REMOTE_PLAINTEXT&&e.APP_ENV!=='production';
  if(e.AGENT_RUNTIME_ENABLED){
    if(!e.AGENT_RUNTIME_URL||!e.AGENT_RUNTIME_AUTH_KEY||!e.AGENT_CONTROL_PLANE_KEY||!e.AGENT_RUNTIME_IMAGE_DIGEST)invalid.push('AGENT_RUNTIME_CONFIGURATION');
    if(e.AGENT_RUNTIME_URL){const u=new URL(e.AGENT_RUNTIME_URL);if(u.username||u.password||u.search||u.hash||!['http:','https:'].includes(u.protocol))invalid.push('AGENT_RUNTIME_URL');}
  }
  if(e.SKILL_SANDBOX_URL||e.SKILL_SANDBOX_AUTH_KEY){
    if(!e.SKILL_SANDBOX_URL||!e.SKILL_SANDBOX_AUTH_KEY||!e.AGENT_CONTROL_PLANE_KEY)invalid.push('SKILL_SANDBOX_CONFIGURATION');
    if(e.SKILL_SANDBOX_URL){const u=new URL(e.SKILL_SANDBOX_URL);if(u.username||u.password||u.search||u.hash||u.pathname!=='/'||!['http:','https:'].includes(u.protocol))invalid.push('SKILL_SANDBOX_URL');}
  }
  if(!local(e.MYSQL_HOST)&&e.MYSQL_TLS_MODE!=='required'&&!approvedPlaintext) invalid.push('MYSQL_TLS_MODE');
  if(!local(e.REDIS_HOST)&&((e.REDIS_TLS_MODE!=='required'&&!approvedPlaintext)||!e.REDIS_PASSWORD)) invalid.push('REDIS_TLS_MODE','REDIS_PASSWORD');
  if(e.APP_ENV==='production'&&(e.TEST_CAPTCHA_ENABLED||e.MOCK_PROVIDER_ENABLED||!e.WEB_ORIGIN.startsWith('https:'))) invalid.push('TEST_CAPTCHA_ENABLED','MOCK_PROVIDER_ENABLED','WEB_ORIGIN');
  if(e.TEST_CAPTCHA_ENABLED&&e.APP_ENV!=='test') invalid.push('TEST_CAPTCHA_ENABLED');
  if(e.APP_ENV==='test'&&(e.TEST_DATABASE_CONFIRMED!==e.MYSQL_DATABASE||!e.REDIS_KEY_PREFIX.startsWith('ai-studio:test:'))) invalid.push('TEST_DATABASE_CONFIRMED','MYSQL_DATABASE','REDIS_KEY_PREFIX');
  if(e.APP_ENV!=='test'&&(e.TEST_DATABASE_CONFIRMED||e.REDIS_KEY_PREFIX.includes(':test'))) invalid.push('TEST_DATABASE_CONFIRMED','REDIS_KEY_PREFIX');
  const namespace={development:'ai-studio:dev',test:'ai-studio:test:',production:'ai-studio:prod'}[e.APP_ENV];
  if(e.APP_ENV==='test'?!e.REDIS_KEY_PREFIX.startsWith(namespace):!(e.REDIS_KEY_PREFIX===namespace||e.REDIS_KEY_PREFIX.startsWith(namespace+':')))invalid.push('REDIS_KEY_PREFIX');
  if(e.MINIO_ENDPOINT){try{const u=new URL(e.MINIO_ENDPOINT);if(u.username||u.password||u.search||u.hash||u.pathname!=='/'||!['http:','https:'].includes(u.protocol)||(u.protocol==='http:'&&(!e.MINIO_ALLOW_HTTP||e.APP_ENV==='production')))invalid.push('MINIO_ENDPOINT','MINIO_ALLOW_HTTP');}catch{invalid.push('MINIO_ENDPOINT');}}
  if(invalid.length) throw new Error('环境隔离校验失败：'+[...new Set(invalid)].join('、'));
  return e;
}
export function tlsOptions(mode:string,ca?:string,servername?:string){ return mode==='required'?{rejectUnauthorized:true, ...(ca?{ca:readFileSync(ca)}:{}), ...(servername?{servername}: {})}:undefined; }
export function redisOptions(e:Env){return {host:e.REDIS_HOST,port:e.REDIS_PORT,username:e.REDIS_USERNAME||undefined,password:e.REDIS_PASSWORD||undefined,db:e.REDIS_DB,tls:tlsOptions(e.REDIS_TLS_MODE,e.REDIS_TLS_CA_FILE,e.REDIS_TLS_SERVERNAME),connectTimeout:5000,maxRetriesPerRequest:1,enableOfflineQueue:false};}
export function isPotentiallyTrustworthyOrigin(origin:string){const url=new URL(origin);return url.protocol==='https:'||url.hostname==='localhost'||url.hostname==='127.0.0.1'||url.hostname==='::1';}
