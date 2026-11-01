import { readFile,readdir,mkdir,writeFile,stat } from 'node:fs/promises';
import { spawn } from 'node:child_process';
import { resolve,relative,join } from 'node:path';
import { parse } from 'dotenv';

const secretNames=['MYSQL_PASSWORD','REDIS_PASSWORD','MINIO_SECRET_KEY','CREDENTIAL_ENCRYPTION_KEY','SESSION_TOKEN_PEPPER','CAPTCHA_HMAC_KEY','ADMIN_INITIAL_PASSWORD'];
const needles:string[]=[];
for(const name of ['.env.local','.env.test']){try{const values=parse(await readFile(name));for(const key of secretNames)if(values[key]?.length>=8)needles.push(values[key]);}catch{/* 未配置的环境不构造假秘密。 */}}
if(!needles.length)throw new Error('缺少私密配置，不能执行实际秘密扫描');
const unique=[...new Set(needles)],max=Math.max(...unique.map(x=>Buffer.byteLength(x))),findings:{file:string;kind:string}[]=[];let files=0,traces=0;
async function scan(path:string){
  const metadata=await stat(path);if(metadata.isDirectory()){for(const child of await readdir(path))await scan(join(path,child));return;}
  files++;const file=relative('.',path);
  if(path.endsWith('.zip')){
    traces++;const child=spawn('/usr/bin/unzip',['-p',path],{stdio:['ignore','pipe','ignore']});let tail=Buffer.alloc(0),found=false;
    for await(const chunk of child.stdout){const bytes=Buffer.concat([tail,chunk]);if(unique.some(value=>bytes.includes(Buffer.from(value))))found=true;tail=bytes.subarray(Math.max(0,bytes.length-max));}
    const exit=await new Promise<number|null>(done=>{if(child.exitCode!==null)done(child.exitCode);else child.once('close',done);});if(exit!==0)findings.push({file,kind:'归档无法完整扫描'});if(found)findings.push({file,kind:'检测到私密值，内容不输出'});return;
  }
  const bytes=await readFile(path);if(unique.some(value=>bytes.includes(Buffer.from(value))))findings.push({file,kind:'检测到私密值，内容不输出'});
}
for(const root of ['apps','packages','scripts','tests','docs','dist','output'])try{await scan(resolve(root));}catch(error){if((error as NodeJS.ErrnoException).code!=='ENOENT')throw error;}
const permissions=[];
for(const path of ['.env.local','.env.test'])try{const mode=(await stat(path)).mode&0o777;permissions.push({file:path,mode:mode.toString(8)});if(mode!==0o600)findings.push({file:path,kind:'私密环境文件权限不是0600'});}catch{/* 文件缺失已在前置处理。 */}
const report={status:findings.length?'FAIL':'PASS',createdAt:new Date().toISOString(),files,traces,permissions,findings,scope:'源码、构建、文档、测试输出及解压Trace的实际私密值扫描；不是漏洞不存在或图片OCR保证。私密环境原件和备份不纳入公开材料扫描。'};
await mkdir('output/security',{recursive:true});const path=`output/security/secrets-${new Date().toISOString().replace(/[:.]/g,'-')}.json`;await writeFile(path,JSON.stringify(report,null,2));console.log(JSON.stringify(report));if(findings.length)process.exitCode=1;
