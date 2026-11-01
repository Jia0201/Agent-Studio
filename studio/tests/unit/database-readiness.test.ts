import { describe, expect, it, vi } from 'vitest';
import { assertAuthSchemaReady, databaseSchemaError } from '../../packages/database/readiness';

describe('登录数据库结构就绪与安全错误', () => {
  it('嵌套查询超时返回可识别的 503，不透传 SQL',()=>{
    const error=databaseSchemaError({cause:{code:'DATABASE_QUERY_TIMEOUT',sql:'private sql'}})!;
    expect(error.statusCode).toBe(503);expect(error.code).toBe('DATABASE_UNAVAILABLE');
    expect(error.message).toContain('先确认结果');expect(JSON.stringify(error)).not.toContain('private sql');
  });
  it.each(['ER_NO_SUCH_TABLE', 'ER_BAD_FIELD_ERROR'])('识别嵌套 %s，不泄露原 SQL', code => {
    const original = { message: 'select private_field', cause: { code, sql: 'sensitive sql', parameters: ['secret'] } };
    const error = databaseSchemaError(original)!;
    expect(error.statusCode).toBe(503);
    expect(error.code).toBe('DATABASE_SCHEMA_NOT_READY');
    expect(error.message).toContain('数据库迁移');
    expect(JSON.stringify(error)).not.toMatch(/private_field|sensitive sql|secret/);
  });
  it('不把网络或密码错误误报为迁移问题，并限制 cause 循环', () => {
    const cyclic: { cause?: unknown } = {}; cyclic.cause = cyclic;
    for (const error of [null, 'error', cyclic, { code: 'ECONNREFUSED' }, { code: 'ER_ACCESS_DENIED_ERROR' }]) expect(databaseSchemaError(error)).toBeNull();
  });
  it('健康检查验证实际租户表，缺表时拒绝就绪', async () => {
    const missing = Object.assign(new Error('missing'), { code: 'ER_NO_SUCH_TABLE' });
    const query = vi.fn().mockRejectedValueOnce(missing).mockResolvedValueOnce([[], []]);
    await expect(assertAuthSchemaReady({ query })).rejects.toBe(missing);
    await expect(assertAuthSchemaReady({ query })).resolves.toBeUndefined();
    expect(query.mock.calls[0][0]).toMatch(/w\.tenant_id/);
    expect(query.mock.calls[0][0]).toMatch(/tenant_memberships/);
    expect(query.mock.calls[0][0]).toMatch(/platform_role_grants/);
    expect(query.mock.calls[0][0]).toMatch(/LIMIT 0/);
  });
});
