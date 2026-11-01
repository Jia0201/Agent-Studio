import { AppError } from '../domain/security';

/** Drizzle 将 MySQL 错误放在 cause 中；只暴露稳定错误码，不透传 SQL 或参数。 */
export function databaseSchemaError(error: unknown): AppError | null {
  let cause = error;
  for (let depth = 0; cause && typeof cause === 'object' && depth < 5; depth++) {
    const current = cause as { code?: string; cause?: unknown };
    if (current.code === 'ER_NO_SUCH_TABLE' || current.code === 'ER_BAD_FIELD_ERROR') {
      return new AppError(503, '数据库结构未就绪，请由管理员执行当前版本的数据库迁移后重试', 'DATABASE_SCHEMA_NOT_READY');
    }
    if (['DATABASE_QUERY_TIMEOUT','DATABASE_ACQUIRE_TIMEOUT','DATABASE_CONNECTION_LOST','ETIMEDOUT','ECONNRESET','EPIPE','PROTOCOL_CONNECTION_LOST','ER_CON_COUNT_ERROR'].includes(current.code??'')) {
      return new AppError(503, '数据库连接超时或中断，请稍后重试；如正在保存或发布，请先确认结果，避免重复提交', 'DATABASE_UNAVAILABLE');
    }
    cause = current.cause;
  }
  return null;
}

/** 连通检查不能证明登录可用；LIMIT 0 校验租户鉴权结构，不读取账号或密钥。 */
export async function assertAuthSchemaReady(database: { query(sql: string): Promise<unknown> }) {
  await database.query(`SELECT w.tenant_id, t.id, t.system_key, t.default_workspace_id, tm.id, p.id
    FROM workspaces w
    LEFT JOIN tenants t ON t.id = w.tenant_id
    LEFT JOIN tenant_memberships tm ON tm.tenant_id = t.id
    LEFT JOIN platform_role_grants p ON p.user_id = tm.user_id
    LIMIT 0`);
}
