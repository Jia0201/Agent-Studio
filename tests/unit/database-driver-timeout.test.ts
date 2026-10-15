import {it,expect} from 'vitest';
import mysql,{type Connection,type ResultSetHeader} from 'mysql2';
import type {Server as NetServer,AddressInfo} from 'node:net';
import {resilientPool} from '../../packages/database/resilience';

// TCP protocol test double only: no database, Docker, credentials or remote requests.
it('真实 mysql2 驱动丢弃无响应连接，下一次借用重连且不重放原语句',async()=>{
  const accepted:Connection[]=[],queries:string[]=[];
  const server=mysql.createServer(connection=>{
    accepted.push(connection);connection.on('error',()=>{});
    connection.serverHandshake({protocolVersion:10,serverVersion:'8.0.0-test',connectionId:accepted.length,statusFlags:2,characterSet:45,capabilityFlags:0x8209});
    connection.on('query',(query:string)=>{queries.push(query);if(query==='SELECT healthy')connection.writeOk({affectedRows:1});});
    connection.on('quit',()=>connection.destroy());
  });
  const socket=(server as unknown as {_server:NetServer})._server;
  await new Promise<void>(resolve=>socket.listen(0,'127.0.0.1',resolve));
  const pool=resilientPool(mysql.createPool({host:'127.0.0.1',port:(socket.address() as AddressInfo).port,user:'test',connectionLimit:1,connectTimeout:500}).promise(),{queryTimeoutMs:200,acquireTimeoutMs:500});
  try{
    await expect(pool.query('UPDATE blocked SET value=1')).rejects.toMatchObject({code:'DATABASE_QUERY_TIMEOUT'});
    const [result]=await pool.query<ResultSetHeader>('SELECT healthy');
    expect(result.affectedRows).toBe(1);expect(accepted).toHaveLength(2);
    expect(queries).toEqual(['UPDATE blocked SET value=1','SELECT healthy']);
  }finally{await pool.end();for(const connection of accepted)connection.destroy();await new Promise<void>((resolve,reject)=>socket.close(error=>error?reject(error):resolve()));}
});
