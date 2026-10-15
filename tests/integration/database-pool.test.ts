import { describe, expect, it } from 'vitest';
import type { PoolConnection, RowDataPacket } from 'mysql2/promise';
import { connectDatabase } from '../../packages/database';
import { loadEnvironment } from '../../scripts/cli';

/** Read-only against the explicitly configured test database; no table or row mutations. */
describe('远程测试 MySQL 进程连接池', () => {
  it('API 同时持有 12 条连接，第 13 项等待归还，所有连接均为 UTC 且可复用', async () => {
    const env=loadEnvironment(true);
    const {pool}=connectDatabase({...env,MYSQL_CONNECTION_LIMIT:1,MYSQL_API_CONNECTION_LIMIT:12},'api');
    const held:PoolConnection[]=[];
    let extra:Promise<PoolConnection>|undefined;
    try{
      await Promise.all(Array.from({length:12},async()=>{held.push(await pool.getConnection());}));
      const details=await Promise.all(held.map(async connection=>{
        const [rows]=await connection.query<RowDataPacket[]>('SELECT CONNECTION_ID() AS id, @@session.time_zone AS timezone');
        return rows[0];
      }));
      expect(new Set(details.map(row=>String(row.id))).size).toBe(12);
      expect(details.every(row=>row.timezone==='+00:00')).toBe(true);
      let acquired=false;
      extra=pool.getConnection().then(connection=>{acquired=true;return connection;});
      await new Promise(resolve=>setTimeout(resolve,75));
      expect(acquired).toBe(false);
      held.pop()!.release();
      const reused=await extra;held.push(reused);extra=undefined;
      const [rows]=await reused.query<RowDataPacket[]>('SELECT CONNECTION_ID() AS id');
      expect(details.some(row=>String(row.id)===String(rows[0].id))).toBe(true);
    }finally{
      for(const connection of held)connection.release();
      if(extra)(await extra).release();
      await pool.end();
    }
  });
  it('Worker 的独立预算为 4，API 上限不会泄漏进 Worker',async()=>{
    const env=loadEnvironment(true);
    const {pool}=connectDatabase({...env,MYSQL_CONNECTION_LIMIT:1,MYSQL_API_CONNECTION_LIMIT:12,MYSQL_WORKER_CONNECTION_LIMIT:4},'worker');
    const held:PoolConnection[]=[];
    let waiting:Promise<PoolConnection>|undefined;
    try{
      await Promise.all(Array.from({length:4},async()=>{held.push(await pool.getConnection());}));
      let acquired=false;
      waiting=pool.getConnection().then(connection=>{acquired=true;return connection;});
      await new Promise(resolve=>setTimeout(resolve,75));
      expect(acquired).toBe(false);
      held.pop()!.release();
      held.push(await waiting);waiting=undefined;
    }finally{
      for(const connection of held)connection.release();
      if(waiting)(await waiting).release();
      await pool.end();
    }
  });
});
