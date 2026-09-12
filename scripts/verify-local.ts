import { spawn } from 'node:child_process';
import { mkdir,readFile,writeFile,readdir } from 'node:fs/promises';
import { createHash } from 'node:crypto';
import { join,relative } from 'node:path';

const directory=`output/verification/${new Date().toISOString().replace(/[:.]/g,'-')}`;await mkdir(directory,{recursive:true});
const sourceFiles:string[]=[];
async function collect(path:string){for(const entry of await readdir(path,{withFileTypes:true})){const target=join(path,entry.name);if(entry.isDirectory())await collect(target);else if(/\.(tsx?|css|html|json|sql)$/.test(entry.name))sourceFiles.push(target);}}
for(const root of ['apps','packages'])await collect(root);sourceFiles.push('package.json','pnpm-lock.yaml','pnpm-workspace.yaml','tsconfig.json');
const hash=createHash('sha256');for(const path of sourceFiles.sort()){hash.update(path);hash.update(await readFile(path));}
const runtimeFingerprint=hash.digest('hex'),checks=[];
for(const [name,args] of [['lint',['lint']],['typecheck',['typecheck']],['build',['build']],['audit',['audit','--registry=https://registry.npmjs.org']],['environment',['env:check']]] as const){
  const start=Date.now(),child=spawn('pnpm',[...args],{stdio:['ignore','pipe','pipe']});let output='';
  child.stdout.on('data',chunk=>{output+=chunk;process.stdout.write(chunk);});child.stderr.on('data',chunk=>{output+=chunk;process.stderr.write(chunk);});
  const exitCode=await new Promise<number>(done=>{child.once('exit',code=>done(code??1));child.once('error',()=>done(1));});const log=`${directory}/${name}.log`;await writeFile(log,output);
  checks.push({name,command:'pnpm '+args.join(' '),status:exitCode===0?'PASS':'FAIL',exitCode,durationMs:Date.now()-start,log});
}
const report={createdAt:new Date().toISOString(),runtimeFingerprint,node:process.version,scope:'本机 lint、类型、构建、依赖审查和真实开发连接；不执行收费调用，不等于全部94项验收',files:sourceFiles.map(path=>relative('.',path)),checks};await writeFile(`${directory}/results.json`,JSON.stringify(report,null,2));console.log(`验证报告：${directory}/results.json`);if(checks.some(c=>c.exitCode))process.exitCode=1;
