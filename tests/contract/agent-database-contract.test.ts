import { readFileSync } from 'node:fs';
import { describe, expect, it } from 'vitest';

const migration = readFileSync(new URL('../../packages/database/migrations/0014_pale_thundra.sql', import.meta.url), 'utf8');
const tableSql = (name: string) => {
  const match = migration.match(new RegExp('CREATE TABLE `'+name+'` \\([\\s\\S]*?\\n\\);'));
  if (!match) throw new Error(`migration 中缺少 ${name}`);
  return match[0];
};

describe('Agent Studio WP-01 数据库合同', () => {
  it('0014 为纯增量迁移，不重写旧模型运行与资产表', () => {
    expect(migration).not.toMatch(/(?:ALTER|DROP|TRUNCATE) TABLE `(runs|attempts|deployments|artifacts|outbox_events)`/);
    expect(migration).not.toContain('DELETE FROM');
    expect(migration).not.toContain('FLUSHDB');
  });

  it('C1 不可变版本和成员模型绑定具有版本唯一身份', () => {
    expect(tableSql('agent_application_versions')).toContain('UNIQUE(`application_id`,`version`)');
    expect(tableSql('agent_application_versions')).toContain('UNIQUE(`application_id`,`content_hash`,`compiler_version`)');
    expect(tableSql('agent_member_versions')).toContain('UNIQUE(`application_version_id`,`member_key`)');
    expect(tableSql('agent_model_bindings')).toContain('`model_deployment_version` int NOT NULL');
    expect(tableSql('agent_model_bindings')).toContain('`endpoint_contract_hash` varchar(64) NOT NULL');
  });

  it('C4 Run 游标与事件去重均由普通列和唯一约束表达', () => {
    expect(tableSql('agent_runs')).toContain('`next_event_sequence` bigint unsigned NOT NULL');
    expect(tableSql('agent_events')).toContain('UNIQUE(`run_id`,`event_sequence`)');
    expect(tableSql('agent_events')).toContain('UNIQUE(`source_id`,`run_id`,`source_event_id`)');
    expect(tableSql('agent_events')).toContain('`payload_hash` varchar(64) NOT NULL');
  });

  it('C5 接管和副作用账本使用稳定代次、epoch 与操作身份', () => {
    expect(tableSql('agent_runs')).toContain('`dispatch_revision` int NOT NULL');
    expect(tableSql('agent_runs')).toContain('`lease_epoch` bigint unsigned NOT NULL');
    expect(tableSql('agent_runtime_executions')).toContain('UNIQUE(`run_id`,`dispatch_revision`)');
    expect(tableSql('agent_operation_ledger')).toContain('UNIQUE(`run_id`,`operation_id`)');
    expect(tableSql('agent_operation_ledger')).toContain('`upstream_idempotency_key` varchar(200)');
  });

  it('C3 Agent 资产使用 owner/scope/operation/output 物理唯一键', () => {
    const intent = tableSql('agent_artifact_intents');
    expect(intent).toContain('`workspace_id` varchar(36) NOT NULL');
    expect(intent).toContain('`owner_user_id` varchar(36) NOT NULL');
    expect(intent).toContain('UNIQUE(`workspace_id`,`owner_user_id`,`scope_type`,`scope_key`,`producer_operation_id`,`output_key`)');
    expect(tableSql('agent_asset_links')).toContain('UNIQUE(`asset_id`,`owner_type`,`owner_id`,`purpose`)');
  });

  it('所有首批私有 Agent 表显式保存 workspace 与 owner', () => {
    for (const table of ['agent_applications', 'agent_application_drafts', 'agent_application_versions', 'agent_member_versions', 'agent_model_bindings', 'agent_resources', 'agent_resource_versions', 'agent_sessions', 'agent_runs', 'agent_runtime_executions', 'agent_operation_ledger', 'agent_events', 'agent_artifact_intents', 'agent_asset_links']) {
      const sql = tableSql(table);
      expect(sql, table).toContain('`workspace_id` varchar(36) NOT NULL');
      expect(sql, table).toContain('`owner_user_id` varchar(36) NOT NULL');
    }
  });
});
