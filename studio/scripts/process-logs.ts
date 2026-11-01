import {createWriteStream,mkdirSync} from 'node:fs';
import {resolve} from 'node:path';
import type {ChildProcess} from 'node:child_process';

/** Each local start has its own directory; logs never overwrite previous evidence. */
export function localLogDirectory(){
  const directory=process.env.STUDIO_LOG_RUN_DIRECTORY??resolve('output/logs',`${new Date().toISOString().replace(/[:.]/g,'-')}-${process.pid}`);
  mkdirSync(directory,{recursive:true,mode:0o700});process.env.STUDIO_LOG_RUN_DIRECTORY=directory;return directory;
}
export function pipeProcessLogs(child:ChildProcess,name:string){
  const path=resolve(localLogDirectory(),`${name}.log`),log=createWriteStream(path,{flags:'a',mode:0o600});
  log.on('error',error=>console.error(JSON.stringify({event:'log.write.failed',component:name,code:(error as NodeJS.ErrnoException).code})));
  child.stdout?.pipe(log,{end:false});child.stderr?.pipe(log,{end:false});
  child.stdout?.pipe(process.stdout,{end:false});child.stderr?.pipe(process.stderr,{end:false});
  child.once('close',()=>log.end());
  console.log(`本地日志 ${name}: ${path}`);
}
