import { describe,expect,it } from 'vitest';
import { assertTestExecutionTarget } from '../../packages/domain/test-environment';
import type { Env } from '../../packages/domain/env';
const local={APP_ENV:'test',MYSQL_DATABASE:'isolated_case',TEST_DATABASE_CONFIRMED:'isolated_case',REDIS_KEY_PREFIX:'ai-studio:test:case',MYSQL_HOST:'127.0.0.1',REDIS_HOST:'localhost',MYSQL_TLS_MODE:'disabled',REDIS_TLS_MODE:'disabled',MINIO_ENDPOINT:'http://127.0.0.1:9000'} as Env;
describe('自动验收目标在任何连接前确认',()=>{
  it('本次显式批准仅豁免匹配的测试库传输，不绕过生产、目标和命名空间校验',()=>{
    const remote={...local,MYSQL_HOST:'db.example.com',ALLOW_REMOTE_PLAINTEXT:true};
    const approved={explicitFile:'.env.test',remoteConfirmation:local.MYSQL_DATABASE,plaintextConfirmation:local.MYSQL_DATABASE};
    expect(()=>assertTestExecutionTarget(remote,approved)).not.toThrow();
    expect(()=>assertTestExecutionTarget(remote,{...approved,plaintextConfirmation:'other'})).toThrow('加密连接');
    expect(()=>assertTestExecutionTarget({...remote,ALLOW_REMOTE_PLAINTEXT:false},approved)).toThrow('加密连接');
    expect(()=>assertTestExecutionTarget(remote,{...approved,remoteConfirmation:'other'})).toThrow('显式指定');
    expect(()=>assertTestExecutionTarget({...remote,APP_ENV:'production'},approved)).toThrow('隔离确认');
    expect(()=>assertTestExecutionTarget({...remote,REDIS_KEY_PREFIX:'ai-studio:prod'},approved)).toThrow('隔离确认');
  });
  it('接受本机已隔离测试服务',()=>expect(()=>assertTestExecutionTarget(local,{})).not.toThrow());
  it('不因旧远程明文豁免或默认.env.test自动连接',()=>{
    const remote={...local,MYSQL_HOST:'db.example.com',ALLOW_REMOTE_PLAINTEXT:true};
    expect(()=>assertTestExecutionTarget(remote,{})).toThrow('显式指定');
    expect(()=>assertTestExecutionTarget(remote,{explicitFile:'.env.remote-test',remoteConfirmation:local.MYSQL_DATABASE})).toThrow('加密连接');
  });
  it('远程须显式目标、库确认和TLS同时满足',()=>{
    const remote={...local,MYSQL_HOST:'db.example.com',MYSQL_TLS_MODE:'required' as const};
    expect(()=>assertTestExecutionTarget(remote,{explicitFile:'.env.remote-test',remoteConfirmation:'wrong'})).toThrow();
    expect(()=>assertTestExecutionTarget(remote,{explicitFile:'.env.remote-test',remoteConfirmation:local.MYSQL_DATABASE})).not.toThrow();
    expect(()=>assertTestExecutionTarget({...remote,MINIO_ENDPOINT:'http://objects.example.com'},{explicitFile:'.env.remote-test',remoteConfirmation:local.MYSQL_DATABASE})).toThrow('加密连接');
  });
  it('生产环境和共享Redis命名空间不能用验收豁免绕过',()=>{
    expect(()=>assertTestExecutionTarget({...local,APP_ENV:'production'},{})).toThrow();
    expect(()=>assertTestExecutionTarget({...local,REDIS_KEY_PREFIX:'ai-studio:prod'},{})).toThrow();
  });
});
