import { access, chmod, copyFile } from 'node:fs/promises';
import { constants } from 'node:fs';
import { resolve } from 'node:path';

const profiles=[
  {source:'config/env/development.example',target:'.env.local'},
  {source:'config/env/server-test.example',target:'.env.server-test'},
] as const;

for(const profile of profiles){
  try{await access(resolve(profile.target));throw new Error(`私密配置已存在，拒绝覆盖：${profile.target}`);}catch(error){if((error as NodeJS.ErrnoException).code!=='ENOENT')throw error;}
  await copyFile(resolve(profile.source),resolve(profile.target),constants.COPYFILE_EXCL);
  await chmod(resolve(profile.target),0o600);
}
console.log('已创建开发与服务器测试私密配置骨架，权限 0600；请分别填写，模板不含连接信息或秘密。');
