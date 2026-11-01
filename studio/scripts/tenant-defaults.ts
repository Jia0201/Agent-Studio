import { eq } from 'drizzle-orm';
import { loadEnvironment } from './cli';
import { connectDatabase, users } from '../packages/database';
import { normalizePhone } from '../packages/domain/security';
import { migrateDefaultTenant } from '../packages/domain/tenant-defaults';

// 默认只预览；仅处理明确选择的开发／测试库，不在服务启动或登录时执行。
const env=loadEnvironment(process.argv.includes('--test'));
if(env.APP_ENV==='production')throw new Error('本命令不处理生产租户归属');
const phone=env.ADMIN_PHONE;
if(!phone)throw new Error('请在私密环境配置 ADMIN_PHONE，明确指定默认租户管理员');
const {db,pool}=connectDatabase(env);
try{
  const [admin]=await db.select({id:users.id}).from(users).where(eq(users.phone,normalizePhone(phone)));
  if(!admin)throw new Error('指定的管理员账号尚未开通，先使用 admin:init 初始化账号再执行归属预览');
  console.log(JSON.stringify(await migrateDefaultTenant(db,admin.id,process.argv.includes('--apply')),null,2));
}finally{await pool.end();}
