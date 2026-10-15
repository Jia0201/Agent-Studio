import {describe,it,expect,vi} from 'vitest';
import type {Pool,PoolConnection} from 'mysql2/promise';
import {resilientPool} from '../../packages/database/resilience';

describe('数据库失联边界',()=>{
  it('查询卡住时销毁连接、结束等待，不自动重放 SQL',async()=>{
    vi.useFakeTimers();
    const connection={query:vi.fn(()=>new Promise(()=>{})),destroy:vi.fn(),release:vi.fn()};
    const raw={getConnection:vi.fn(async()=>connection)} as unknown as Pool;
    try{
      const pool=resilientPool(raw,{queryTimeoutMs:100,acquireTimeoutMs:50});
      const result=pool.query('UPDATE sample SET value=1');
      const assertion=expect(result).rejects.toMatchObject({code:'DATABASE_QUERY_TIMEOUT'});
      await vi.advanceTimersByTimeAsync(100);await assertion;
      expect(connection.destroy).toHaveBeenCalledTimes(1);expect(connection.query).toHaveBeenCalledTimes(1);
      expect(connection.release).not.toHaveBeenCalled();
    }finally{vi.useRealTimers();}
  });
  it('连接等待有上限，迟到的连接立即归还且不执行查询',async()=>{
    vi.useFakeTimers();let resolve!:(value:PoolConnection)=>void;
    const connection={query:vi.fn(),release:vi.fn()};
    const raw={getConnection:()=>new Promise<PoolConnection>(r=>{resolve=r;})} as Pool;
    try{
      const result=resilientPool(raw,{queryTimeoutMs:100,acquireTimeoutMs:50}).query('SELECT 1');
      const assertion=expect(result).rejects.toMatchObject({code:'DATABASE_ACQUIRE_TIMEOUT'});
      await vi.advanceTimersByTimeAsync(50);await assertion;
      resolve(connection as unknown as PoolConnection);await vi.advanceTimersByTimeAsync(0);
      expect(connection.release).toHaveBeenCalledTimes(1);expect(connection.query).not.toHaveBeenCalled();
    }finally{vi.useRealTimers();}
  });
  it('事务内 query/execute 与提交同样受限，正常查询保留参数和结果',async()=>{
    const connection={query:vi.fn(async()=>[[{ok:1}],[]]),execute:vi.fn(async()=>[[],[]]),release:vi.fn(),destroy:vi.fn()};
    const raw={getConnection:async()=>connection} as unknown as Pool;
    const pool=resilientPool(raw,{queryTimeoutMs:100,acquireTimeoutMs:50});
    const client=await pool.getConnection();
    await expect(client.query('SELECT ?', [7])).resolves.toEqual([[{ok:1}],[]]);
    expect(connection.query).toHaveBeenCalledWith('SELECT ?', [7]);
    await client.beginTransaction();await client.execute('UPDATE sample SET value=?',[8]);await client.commit();
    expect(connection.query).toHaveBeenCalledWith('START TRANSACTION');expect(connection.query).toHaveBeenCalledWith('COMMIT');
    client.release();expect(connection.release).toHaveBeenCalledTimes(1);
  });
});
