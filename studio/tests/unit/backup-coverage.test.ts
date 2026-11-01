import { afterEach, describe, expect, it, vi } from 'vitest';
import type { Env } from '../../packages/domain/env';
import { assertCurrentBackupCoverage, assertLegacyBackupCoverage, currentBackupInventory, inspectLegacyBackupCoverage, legacyBackupTables } from '../../scripts/backup-coverage';

const blocked = vi.hoisted(() => ({ database: vi.fn(() => { throw new Error('不允许连接数据库'); }), storage: vi.fn(() => { throw new Error('不允许创建对象存储客户端'); }), mkdir: vi.fn() }));
vi.mock('../../packages/database/index', () => ({ connectDatabase: blocked.database }));
vi.mock('../../packages/domain/storage', () => ({ MinioStorage: blocked.storage, objectKey: vi.fn(), storageDate: vi.fn() }));
vi.mock('node:fs/promises', () => ({ mkdir: blocked.mkdir, writeFile: vi.fn(), readFile: vi.fn(), copyFile: vi.fn() }));
import { runBackup, runRestoreVerify } from '../../scripts/ops';

afterEach(() => vi.clearAllMocks());
describe('旧备份覆盖失败关闭（不连接任何数据库或MinIO）', () => {
  it('纯范围比较允许精确旧20表，但不代表实际备份已验证', () => { expect(inspectLegacyBackupCoverage({ tables: legacyBackupTables, objectStorageTables: ['artifacts'] }).complete).toBe(true); });
  it.each(['public_providers', 'user_model_parameter_defaults', 'prompt_templates', 'agent_runs', 'tenants', 'agent_sandbox_objects', '__drizzle_migrations', 'future_unknown_table'])('新增 %s 必须拒绝，不能靠跳过表生成成功', name => { expect(() => assertLegacyBackupCoverage({ tables: [...legacyBackupTables, name], objectStorageTables: ['artifacts'] })).toThrow(expect.objectContaining({ code: 'BACKUP_COVERAGE_INCOMPLETE' })); });
  it('对象域即使不是新增表也必须单独检查', () => { const report = inspectLegacyBackupCoverage({ tables: legacyBackupTables, objectStorageTables: ['artifacts', 'agent_sandbox_objects'] }); expect(report.complete).toBe(false); expect(report.uncoveredObjectStores).toEqual(['agent_sandbox_objects']); });
  it('无清单或缺少表不能假装空数据库备份成功', () => { expect(() => assertLegacyBackupCoverage({ tables: [], objectStorageTables: [] })).toThrow(); expect(inspectLegacyBackupCoverage({ tables: legacyBackupTables.filter(name => name !== 'credentials'), objectStorageTables: ['artifacts'] }).missingTables).toEqual(['credentials']); });
  it('当前Drizzle注册的公共/Agent/租户/沙箱表确实不在旧覆盖范围', () => { const inventory = currentBackupInventory(); expect(inventory.tables).toEqual(expect.arrayContaining(['public_models', 'agent_runs', 'tenants', 'agent_sandbox_objects'])); expect(inventory.objectStorageTables).toContain('agent_sandbox_objects'); expect(() => assertCurrentBackupCoverage()).toThrow(expect.objectContaining({ code: 'BACKUP_COVERAGE_INCOMPLETE' })); });
  it('新版backup在任何数据库/MinIO连接和文件创建之前拒绝，绝不打印成功', async () => { const log = vi.spyOn(console, 'log').mockImplementation(() => {}); try { await expect(runBackup({} as Env)).rejects.toMatchObject({ code: 'BACKUP_COVERAGE_INCOMPLETE' }); expect(blocked.database).not.toHaveBeenCalled(); expect(blocked.storage).not.toHaveBeenCalled(); expect(blocked.mkdir).not.toHaveBeenCalled(); expect(log).not.toHaveBeenCalled(); } finally { log.mockRestore(); } });
  it('旧恢复演练也不允许为新版目标生成PASS', async () => { await expect(runRestoreVerify({} as Env, '/not-read')).rejects.toMatchObject({ code: 'BACKUP_COVERAGE_INCOMPLETE' }); expect(blocked.database).not.toHaveBeenCalled(); expect(blocked.storage).not.toHaveBeenCalled(); expect(blocked.mkdir).not.toHaveBeenCalled(); });
});
