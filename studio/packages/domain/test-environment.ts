import type { Env } from './env';

const loopback=(value:string)=>['localhost','127.0.0.1','::1','[::1]'].includes(value);
/** 自动验收可能迁移、建种子和运行任务，不能继承普通开发的明文远程豁免。 */
export function assertTestExecutionTarget(env:Env,options:{explicitFile?:string;remoteConfirmation?:string;plaintextConfirmation?:string}) {
  if(env.APP_ENV!=='test'||env.TEST_DATABASE_CONFIRMED!==env.MYSQL_DATABASE||!env.REDIS_KEY_PREFIX.startsWith('ai-studio:test:'))throw new Error('测试目标未通过数据库和命名空间隔离确认');
  const minio=env.MINIO_ENDPOINT?new URL(env.MINIO_ENDPOINT):undefined;
  const remote=!loopback(env.MYSQL_HOST)||!loopback(env.REDIS_HOST)||Boolean(minio&&!loopback(minio.hostname));
  if(!remote)return;
  if(!options.explicitFile||options.remoteConfirmation!==env.MYSQL_DATABASE)throw new Error('测试被阻止：远程测试须显式指定 AI_STUDIO_ENV_FILE，并在私密环境配置 AI_STUDIO_TEST_REMOTE_CONFIRM 与 MYSQL_DATABASE 一致；默认不连接外部测试库');
  // 只接受操作员在本次进程中明确确认的专用测试目标；不能由旧开发配置自动继承。
  if(env.ALLOW_REMOTE_PLAINTEXT&&options.plaintextConfirmation===env.MYSQL_DATABASE)return;
  if(!loopback(env.MYSQL_HOST)&&env.MYSQL_TLS_MODE!=='required'||!loopback(env.REDIS_HOST)&&env.REDIS_TLS_MODE!=='required'||minio&&!loopback(minio.hostname)&&minio.protocol!=='https:')throw new Error('测试被阻止：远程 MySQL、Redis 和 MinIO 必须使用验证证书的加密连接，不继承 ALLOW_REMOTE_PLAINTEXT 豁免');
}
