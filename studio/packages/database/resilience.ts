import type {Pool,PoolConnection} from 'mysql2/promise';

type Limits={queryTimeoutMs:number;acquireTimeoutMs:number};
const timeoutError=(code:string)=>Object.assign(new Error(code),{code,statusCode:503});

/** Bound a driver wait, discard unknown connections, and never replay a statement. */
export function resilientPool(raw:Pool,limits:Limits):Pool {
  const acquire=()=>new Promise<PoolConnection>((resolve,reject)=>{
    let expired=false;
    const timer=setTimeout(()=>{expired=true;reject(timeoutError('DATABASE_ACQUIRE_TIMEOUT'));},limits.acquireTimeoutMs);timer.unref();
    raw.getConnection().then(connection=>{
      clearTimeout(timer);if(expired){connection.release();return;}resolve(wrap(connection));
    },error=>{clearTimeout(timer);if(!expired)reject(error);});
  });
  function wrap(connection:PoolConnection):PoolConnection {
    let destroyed=false;
    const invoke=(method:'query'|'execute',args:unknown[])=>new Promise((resolve,reject)=>{
      if(destroyed){reject(timeoutError('DATABASE_CONNECTION_LOST'));return;}
      let settled=false;
      const timer=setTimeout(()=>{
        settled=true;destroyed=true;connection.destroy();reject(timeoutError('DATABASE_QUERY_TIMEOUT'));
      },limits.queryTimeoutMs);timer.unref();
      // Calling through the public promise API preserves placeholders, rowsAsArray and typeCast.
      Promise.resolve().then(()=>Reflect.apply(connection[method],connection,args)).then(value=>{
        clearTimeout(timer);if(!settled){settled=true;resolve(value);}
      },error=>{
        clearTimeout(timer);if(settled)return;settled=true;
        if(['PROTOCOL_SEQUENCE_TIMEOUT','ETIMEDOUT','ECONNRESET','EPIPE','PROTOCOL_CONNECTION_LOST'].includes(error?.code)){
          destroyed=true;connection.destroy();
        }
        reject(error);
      });
    });
    return new Proxy(connection,{get(target,key){
      if(key==='query'||key==='execute')return(...args:unknown[])=>invoke(key,args);
      if(key==='beginTransaction')return()=>invoke('query',['START TRANSACTION']).then(()=>undefined);
      if(key==='commit'||key==='rollback')return()=>invoke('query',[key.toUpperCase()]).then(()=>undefined);
      if(key==='release')return()=>{if(!destroyed)target.release();};
      const value=Reflect.get(target,key);return typeof value==='function'?value.bind(target):value;
    }});
  }
  return new Proxy(raw,{get(target,key){
    if(key==='getConnection')return acquire;
    if(key==='query'||key==='execute')return async(...args:unknown[])=>{
      const connection=await acquire();try{return await Reflect.apply(connection[key],connection,args);}finally{connection.release();}
    };
    const value=Reflect.get(target,key);return typeof value==='function'?value.bind(target):value;
  }});
}
