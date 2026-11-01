import { readFileSync, writeFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { parse } from 'dotenv';
import { z } from 'zod';
import { connectDatabase } from '../packages/database/index';
import { parseEnv } from '../packages/domain/env';
import { AppError } from '../packages/domain/security';
import { bootstrapPlatformAdministrator } from '../packages/domain/tenant-repository';
import { applyLegacyWorkspaceAssignment, previewLegacyWorkspaceAssignment, tenantAssignmentPlanSchema } from '../packages/domain/tenant-migration';

function options(args: string[]) {
  const result: Record<string, string> = {};
  for (let i = 0; i < args.length; i += 2) {
    if (!args[i].startsWith('--') || !args[i + 1] || args[i + 1].startsWith('--') || result[args[i]]) throw new AppError(400, '参数必须是唯一的 --名称 值');
    result[args[i]] = args[i + 1];
  }
  return result;
}
export async function tenantAdminCommand(args: string[]) {
  const action = args[0], opts = options(args.slice(1));
  if (!['bootstrap', 'assignment-preview', 'assignment-apply'].includes(action)) throw new AppError(400, '操作仅支持 bootstrap、assignment-preview、assignment-apply');
  const allowed = action === 'bootstrap' ? ['--env-file', '--confirm-database', '--user-id', '--confirm-user-id', '--reason']
    : action === 'assignment-preview' ? ['--env-file', '--operator-user-id', '--workspace-id', '--tenant-id', '--output']
      : ['--env-file', '--confirm-database', '--operator-user-id', '--plan', '--confirm-plan-hash'];
  if (Object.keys(opts).some(key => !allowed.includes(key))) throw new AppError(400, '存在不受支持的参数；不接受隐含的 dry-run 或忽略未知选项');
  if (!opts['--env-file']) throw new AppError(400, '必须明确指定 --env-file，不默认使用开发或服务器配置');
  const env = parseEnv(parse(readFileSync(resolve(opts['--env-file']), 'utf8')));
  if (action !== 'assignment-preview' && opts['--confirm-database'] !== env.MYSQL_DATABASE) throw new AppError(400, '写入必须通过 --confirm-database 明确确认当前配置的数据库名称');
  const { db, pool } = connectDatabase(env);
  try {
    if (action === 'bootstrap') {
      const userId = z.uuid().parse(opts['--user-id']);
      if (opts['--confirm-user-id'] !== userId) throw new AppError(400, '必须通过 --confirm-user-id 二次确认明确授予平台权限的账号');
      await bootstrapPlatformAdministrator(db, userId, z.string().min(4).max(240).parse(opts['--reason']));
      console.log('已显式授予指定账号平台管理员权限；没有提升其他工作空间管理员。');
    } else if (action === 'assignment-preview') {
      const plan = await previewLegacyWorkspaceAssignment(db, z.uuid().parse(opts['--operator-user-id']), z.uuid().parse(opts['--workspace-id']), z.uuid().parse(opts['--tenant-id']));
      if (opts['--output']) {
        // 不覆盖既有计划，避免人工确认后被后续预览悄悄替换。
        writeFileSync(resolve(opts['--output']), JSON.stringify(plan, null, 2) + '\n', { mode: 0o600, flag: 'wx' });
        console.log('已生成私有归属预览文件；未修改数据库。请复核全部成员及目标租户。');
      } else console.log(JSON.stringify(plan, null, 2));
    } else {
      if (!opts['--plan']) throw new AppError(400, '缺少经过人工复核的 --plan 文件');
      const plan = tenantAssignmentPlanSchema.parse(JSON.parse(readFileSync(resolve(opts['--plan']), 'utf8')));
      if (opts['--confirm-plan-hash'] !== plan.planHash) throw new AppError(400, '必须通过 --confirm-plan-hash 确认预览指纹');
      const result = await applyLegacyWorkspaceAssignment(db, z.uuid().parse(opts['--operator-user-id']), plan);
      console.log(result.replayed ? '该归属计划已经执行，本次未重复写入。' : '旧空间归属已更新，相关会话已撤销；凭据所有者、内容和历史快照保持不变。');
    }
  } finally { await pool.end(); }
}
if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) tenantAdminCommand(process.argv.slice(2)).catch(error => {
  console.error(error instanceof AppError ? error.message : '租户管理命令失败；请核对参数、迁移及数据库连接，未输出秘密。'); process.exitCode = 1;
});
