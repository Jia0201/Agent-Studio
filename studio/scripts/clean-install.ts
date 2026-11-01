import { mkdtemp,cp,mkdir,writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join,resolve } from 'node:path';
import { spawn } from 'node:child_process';
import { createServer } from 'node:net';
import { loadEnvironment } from './cli';

const directory=await mkdtemp(join(tmpdir(),'ai-studio-clean-')),output=`output/verification/clean-${new Date().toISOString().replace(/[:.]/g,'-')}`;await mkdir(output,{recursive:true});
// 仅复制白名单源码与锁文件；不复制 .env、data、output、原 node_modules 或任何用户私密配置。
for(const name of ['apps','packages','scripts','tests','package.json','pnpm-lock.yaml','pnpm-workspace.yaml','tsconfig.json','vite.config.ts','drizzle.config.ts','vitest.config.ts','eslint.config.js','components.json'])try{await cp(resolve(name),join(directory,name),{recursive:true,errorOnExist:true});}catch(error){if((error as NodeJS.ErrnoException).code!=='ENOENT')throw error;}
const steps=[];
for(const args of [['install','--frozen-lockfile','--offline','--ignore-scripts'],['build']]){
  const start=Date.now(),child=spawn('pnpm',args,{cwd:directory,stdio:['ignore','pipe','pipe']});let log='';child.stdout.on('data',chunk=>{log+=chunk;process.stdout.write(chunk);});child.stderr.on('data',chunk=>{log+=chunk;process.stderr.write(chunk);});
  const exitCode=await new Promise<number>(done=>{child.once('exit',code=>done(code??1));child.once('error',()=>done(1));});const path=`${output}/${args[0]}.log`;await writeFile(path,log);steps.push({command:'pnpm '+args.join(' '),exitCode,durationMs:Date.now()-start,log:path});if(exitCode)break;
}
if(steps.length===2&&steps.every(s=>s.exitCode===0)){
  const configured=loadEnvironment(true),socket=createServer(),port=await new Promise<number>((done,reject)=>{socket.once('error',reject);socket.listen(0,'127.0.0.1',()=>done((socket.address() as {port:number}).port));});await new Promise<void>(done=>socket.close(()=>done()));
  const childEnv={...process.env,...Object.fromEntries(Object.entries(configured).filter(([,value])=>value!==undefined).map(([key,value])=>[key,String(value)])),APP_HOST:'127.0.0.1',APP_PORT:String(port),WEB_ORIGIN:`http://127.0.0.1:${port}`};
  const start=Date.now(),child=spawn(process.execPath,['dist/api/main.js'],{cwd:directory,env:childEnv,stdio:['ignore','pipe','pipe']});let log='',ready=false;child.stdout.on('data',chunk=>{log+=chunk;});child.stderr.on('data',chunk=>{log+=chunk;});
  try{for(let attempt=0;attempt<60;attempt++){if(child.exitCode!==null)break;try{const response=await fetch(`http://127.0.0.1:${port}/api/ready`);if(response.ok){ready=true;break;}}catch{/* 等待进程监听。 */}await new Promise(done=>setTimeout(done,250));}}finally{child.kill('SIGTERM');await new Promise<void>(done=>{if(child.exitCode!==null)return done();child.once('exit',()=>done());setTimeout(()=>{child.kill('SIGKILL');done();},5000).unref();});}
  const path=`${output}/start.log`;await writeFile(path,log);steps.push({command:'node dist/api/main.js + GET /api/ready（私密测试配置仅经进程环境传入）',exitCode:ready?0:1,durationMs:Date.now()-start,log:path});
}
const report={id:'ENV-05',status:steps.length===3&&steps.every(s=>s.exitCode===0)?'PASS':'FAIL',createdAt:new Date().toISOString(),node:process.version,temporaryDirectory:directory,steps,scope:'新临时目录仅白名单源码和锁文件，无.env及原node_modules，使用已有pnpm缓存离线干净安装、构建，并以私密测试进程环境启动构建产物通过ready；不是空白操作系统或在线registry可用性测试',cleanup:'临时副本保留供检查，启动验证进程已关闭；未删除原项目或用户数据'};await writeFile(`${output}/results.json`,JSON.stringify(report,null,2));console.log(`干净安装报告：${output}/results.json`);if(report.status!=='PASS')process.exitCode=1;
