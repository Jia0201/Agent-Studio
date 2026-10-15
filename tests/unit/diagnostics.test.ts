import {describe,expect,it,vi} from 'vitest';
import Fastify from 'fastify';
import {tracingChannel} from 'node:diagnostics_channel';
import {diagnosticContext,diagnosticStage,installMysqlDiagnostics,safeErrorDetails,sqlMetadata} from '../../packages/domain/diagnostics';
import {installRequestDiagnostics,requestLogSerializer} from '../../apps/api/observability';

describe('请求与底层错误诊断日志',()=>{
  it('默认快速查询只计入汇总，不为每次借还刷屏',async()=>{
    vi.useFakeTimers();const log={info:vi.fn(),warn:vi.fn(),error:vi.fn()},stop=installMysqlDiagnostics(log,false);
    try{
      await tracingChannel('mysql2:query').tracePromise(async()=>1,{query:'SELECT 1'});
      await tracingChannel('mysql2:pool:connect').tracePromise(async()=>1,{});
      expect(log.info).not.toHaveBeenCalled();
      await vi.advanceTimersByTimeAsync(30000);
      expect(log.info).toHaveBeenCalledWith(expect.objectContaining({event:'mysql.summary',queries:1,failures:0}),'数据库操作汇总');
    }finally{stop();vi.useRealTimers();}
  });
  it('记录 Drizzle cause 的真实错误码，不输出 SQL、参数、Cookie 或密码',()=>{
    const error=new Error('Failed query select secret', {cause:Object.assign(new Error('password=private-value'),{code:'ECONNRESET',errno:-54,syscall:'read',sql:'select secret',parameters:['private-value']})});
    const result=safeErrorDetails(error),serialized=JSON.stringify(result);
    expect(serialized).toContain('ECONNRESET');expect(serialized).toContain('read');
    expect(serialized).not.toMatch(/private-value|Failed query|select secret/);
    const cycle:{cause?:unknown}={};cycle.cause=cycle;expect(safeErrorDetails(cycle).causes.length).toBeLessThanOrEqual(5);
  });
  it('请求和 SQL 只保留路径、操作和表名',()=>{
    expect(requestLogSerializer({id:'req-1',method:'GET',url:'/api/auth/me?token=private-value',headers:{cookie:'private-value'}})).toEqual({id:'req-1',method:'GET',path:'/api/auth/me'});
    expect(sqlMetadata("select * from `sessions` where token_hash='private-value'")).toEqual({operation:'SELECT',table:'sessions'});
    expect(sqlMetadata('unexpected private-value')).toEqual({operation:'OTHER'});
  });
  it('请求日志上下文关联数据库阶段，不改变响应或授权行为',async()=>{
    const app=Fastify();installRequestDiagnostics(app);
    app.get('/test',async request=>({requestId:diagnosticContext.getStore()?.requestId,id:request.id}));
    const response=await app.inject('/test?secret=private-value');
    expect(response.headers['x-request-id']).toBe(response.json().id);expect(response.json().requestId).toBe(response.json().id);
    await app.close();
  });
  it('阶段悬挂会报警，完成/失败都保留耗时且不留下计时器',async()=>{
    vi.useFakeTimers();const log={info:vi.fn(),warn:vi.fn(),error:vi.fn()};let resolve!:(value:number)=>void;
    try{
      const promise=diagnosticContext.run({requestId:'req-test',log},()=>diagnosticStage('auth.session.lookup',()=>new Promise<number>(r=>{resolve=r;})));
      await vi.advanceTimersByTimeAsync(5000);expect(log.warn).toHaveBeenCalledWith(expect.objectContaining({event:'stage.waiting',stage:'auth.session.lookup',requestId:'req-test'}),'阶段仍在等待');
      resolve(7);await expect(promise).resolves.toBe(7);expect(vi.getTimerCount()).toBe(0);
      const error=Object.assign(new Error('sensitive'),{code:'ECONNRESET'});
      await expect(diagnosticContext.run({requestId:'req-test',log},()=>diagnosticStage('auth.session.lookup',async()=>{throw error;}))).rejects.toBe(error);
      expect(JSON.stringify(log.error.mock.calls)).toContain('ECONNRESET');expect(JSON.stringify(log.error.mock.calls)).not.toContain('sensitive');
    }finally{vi.useRealTimers();}
  });
  it('MySQL 驱动日志关联请求并保留完成时间，卸载后停止记录',async()=>{
    const log={info:vi.fn(),warn:vi.fn(),error:vi.fn()},stop=installMysqlDiagnostics(log,true);
    const channel=tracingChannel('mysql2:query');
    try{await diagnosticContext.run({requestId:'req-sql',log},()=>channel.tracePromise(async()=>42,{query:"select * from sessions where token_hash='secret-value'"}));
      expect(log.info).toHaveBeenCalledWith(expect.objectContaining({event:'mysql.start',requestId:'req-sql',operation:'SELECT',table:'sessions'}),'数据库操作开始');
      expect(log.info).toHaveBeenCalledWith(expect.objectContaining({event:'mysql.completed',requestId:'req-sql',durationMs:expect.any(Number)}),'数据库操作完成');
      expect(JSON.stringify(log.info.mock.calls)).not.toContain('secret-value');
    }finally{stop();}
    log.info.mockClear();await channel.tracePromise(async()=>1,{query:'SELECT 1'});expect(log.info).not.toHaveBeenCalled();
  });
});
