import { is } from 'drizzle-orm';
import { getTableConfig, MySqlTable } from 'drizzle-orm/mysql-core';
import * as schema from '../packages/database/schema';
import { AppError } from '../packages/domain/security';

/** 旧备份格式的精确范围，不通过自动加入新表冒充已验证的新恢复系统。 */
export const legacyBackupTables = ['users', 'workspaces', 'memberships', 'sessions', 'providers', 'credentials', 'deployments', 'deployment_versions', 'conversations', 'business_sessions', 'conversation_branches', 'comparison_turns', 'experiments', 'runs', 'attempts', 'run_events', 'usage_events', 'outbox_events', 'artifacts', 'audit_events'] as const;
export type BackupInventory = { tables: readonly string[]; objectStorageTables: readonly string[] };

export function inspectLegacyBackupCoverage(inventory: BackupInventory) {
  const covered: ReadonlySet<string> = new Set(legacyBackupTables), actual = new Set(inventory.tables);
  const uncoveredTables = [...actual].filter(name => !covered.has(name)).sort();
  const missingTables = legacyBackupTables.filter(name => !actual.has(name));
  const uncoveredObjectStores = [...new Set(inventory.objectStorageTables)].filter(name => name !== 'artifacts').sort();
  return { complete: !uncoveredTables.length && !missingTables.length && !uncoveredObjectStores.length, uncoveredTables, missingTables, uncoveredObjectStores };
}

export function assertLegacyBackupCoverage(inventory: BackupInventory): void {
  const report = inspectLegacyBackupCoverage(inventory);
  if (report.complete) return;
  throw new AppError(409, `旧版备份／恢复覆盖不完整，已拒绝生成成功报告。未覆盖表 ${report.uncoveredTables.length} 个，缺少旧格式必需表 ${report.missingTables.length} 个，未覆盖对象存储域 ${report.uncoveredObjectStores.length} 个。请完成 MySQL 全库一致性备份、MinIO 全部私有对象备份及密钥恢复核验；参见 docs/agent-studio/implementation/BACKUP-SAFETY.md。`, 'BACKUP_COVERAGE_INCOMPLETE');
}

/** 在数据库连接、目录创建之前阻止新版 schema 使用旧 20 表备份。 */
export function currentBackupInventory(): BackupInventory {
  const exports: unknown[] = Object.values(schema);
  const tables = exports.filter((value): value is MySqlTable => is(value, MySqlTable)).map(getTableConfig);
  return { tables: tables.map(table => table.name), objectStorageTables: tables.filter(table => table.columns.some(column => ['object_key', 'storage_key'].includes(column.name))).map(table => table.name) };
}
export function assertCurrentBackupCoverage() { assertLegacyBackupCoverage(currentBackupInventory()); }
