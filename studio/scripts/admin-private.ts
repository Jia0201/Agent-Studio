import { readFile,writeFile } from 'node:fs/promises';
import { parse } from 'dotenv';
import { parseEnv } from '../packages/domain/env';
import { connectDatabase,migrateDatabase } from '../packages/database/index';
import { initializeAdmin } from '../apps/api/auth';

process.stdout.write('请输入管理员初始化 JSON（不回显，包含 phone/password）：');
if(process.stdin.isTTY)process.stdin.setRawMode(true);
const raw=await new Promise<string>((resolve,reject)=>{let s='';process.stdin.resume();process.stdin.on('data',function receive(b:Buffer){const v=b.toString();if(v.includes('\u0003')){reject(new Error('已取消'));return;}if(/[\r\n]/.test(v)){s+=v.split(/[\r\n]/)[0];process.stdin.off('data',receive);process.stdin.pause();if(process.stdin.isTTY)process.stdin.setRawMode(false);resolve(s);return;}s+=v;});});
try{
  const input=JSON.parse(raw) as {phone:string;password:string};const privateEnv=parse(await readFile('.env.local'));
  const env=parseEnv(privateEnv);await migrateDatabase(env);const {db,pool}=connectDatabase(env);
  try{await initializeAdmin(db,input.phone,input.password);privateEnv.ADMIN_PHONE=input.phone;privateEnv.ADMIN_INITIAL_PASSWORD=input.password;await writeFile('.env.local',Object.entries(privateEnv).map(([k,v])=>`${k}=${JSON.stringify(v)}`).join('\n')+'\n',{mode:0o600});console.log('\n开发库迁移与管理员初始化成功；未输出手机号或密码。');}finally{await pool.end();}
}catch{console.error('\n管理员初始化失败；未输出秘密。请检查配置、迁移或账号是否已存在。');process.exitCode=1;}
