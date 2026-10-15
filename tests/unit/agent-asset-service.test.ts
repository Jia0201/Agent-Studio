import { Readable } from 'node:stream';
import { describe, expect, it } from 'vitest';
import type { ObjectInfo, StorageService } from '../../packages/domain/storage';
import { AgentAssetService, AgentAssetServiceError, type AgentAssetAccess, type AgentAssetRepository, type AgentAssetReservation, type AgentDeleteClaim, type AgentReadyAsset, type AgentReadClaim, type AgentReconcileClaim, type AgentStoredReceipt } from '../../packages/domain/agent-asset-service';
import { validateAgentAssetContent } from '../../packages/domain/agent-asset-content';
import type { ValidatedAgentArtifactIntent } from '../../packages/domain/agent-assets';

const id = (value: number) => `10000000-0000-4000-8000-${String(value).padStart(12, '0')}`;
const access = (ownerUserId = id(2)): AgentAssetAccess => ({ workspaceId: id(1), ownerUserId, grant: { id: id(90), revision: 1, actions: ['reserve', 'upload', 'finalize', 'read', 'delete', 'reconcile'], expiresAt: new Date('2099-01-01'), revokedAt: null } });
const json = Buffer.from(JSON.stringify({ ok: true }));
const input = (overrides: Partial<ValidatedAgentArtifactIntent> = {}): ValidatedAgentArtifactIntent => ({
  workspaceId: id(1), ownerUserId: id(2), scope: { type: 'run', id: id(3) }, scopeKey: `run:${id(3)}`,
  producerOperationId: 'model-call:1', outputKey: 'result', purpose: 'runtime_output_json', requestHash: 'a'.repeat(64),
  mimeType: 'application/json', sizeBytes: json.length, category: 'attachments', structuralValidator: 'json', ...overrides,
});

type Stored = AgentAssetReservation & { stored?: AgentStoredReceipt; activeReferences: number; retentionUntil: Date | null; deleting?: boolean; deleted?: boolean };

class MemoryRepository implements AgentAssetRepository {
  records = new Map<string, Stored>(); identities = new Map<string, string>(); failRecordStoredOnce = false; sequence = 10;
  private owned(a: AgentAssetAccess, row: Stored) { if (row.workspaceId !== a.workspaceId || row.ownerUserId !== a.ownerUserId || row.deleted) throw new AgentAssetServiceError(404, 'NOT_FOUND', '不存在'); }
  private ready(row: Stored): AgentReadyAsset { if (!row.stored) throw new AgentAssetServiceError(409, 'CONFLICT', '缺少写入凭证'); return { ...row.stored, status: 'ready', workspaceId: row.workspaceId, ownerUserId: row.ownerUserId }; }
  async reserve(_access: AgentAssetAccess, value: ValidatedAgentArtifactIntent) {
    const identity = [value.workspaceId, value.ownerUserId, value.scopeKey, value.producerOperationId, value.outputKey].join('|'), existingId = this.identities.get(identity);
    if (existingId) { const existing = this.records.get(existingId)!; if (existing.requestHash !== value.requestHash) throw new AgentAssetServiceError(409, 'CONFLICT', '幂等冲突'); return existing; }
    const intentId = id(this.sequence++), row: Stored = { intentId, assetId: id(this.sequence++), workspaceId: value.workspaceId, ownerUserId: value.ownerUserId, purpose: value.purpose, requestHash: value.requestHash, mimeType: value.mimeType, sizeBytes: value.sizeBytes, objectKey: `test/accounts/${value.ownerUserId}/sessions/${id(8)}/2026-09-22/attachments/${id(this.sequence++)}.json`, status: 'pending', activeReferences: 0, retentionUntil: null };
    this.records.set(intentId, row); this.identities.set(identity, intentId); return row;
  }
  async claimUpload(a: AgentAssetAccess, intentId: string) { const row = this.records.get(intentId); if (!row) throw new AgentAssetServiceError(404, 'NOT_FOUND', '不存在'); this.owned(a, row); if (!['pending', 'archive_failed'].includes(row.status)) throw new AgentAssetServiceError(409, 'CONFLICT', '不可上传'); row.status = 'uploading'; return row; }
  async recordStored(a: AgentAssetAccess, receipt: AgentStoredReceipt) { const row = this.records.get(receipt.intentId)!; this.owned(a, row); if (this.failRecordStoredOnce) { this.failRecordStoredOnce = false; throw new Error('database unavailable'); } if (row.stored && row.stored.contentHash !== receipt.contentHash) throw new AgentAssetServiceError(409, 'CONFLICT', '内容冲突'); row.stored = receipt; }
  async finalizeReady(a: AgentAssetAccess, receipt: AgentStoredReceipt) { const row = this.records.get(receipt.intentId)!; this.owned(a, row); if (row.status === 'ready') { if (row.stored?.contentHash !== receipt.contentHash) throw new AgentAssetServiceError(409, 'CONFLICT', '内容冲突'); return this.ready(row); } if (!row.stored || row.stored.contentHash !== receipt.contentHash) throw new AgentAssetServiceError(409, 'CONFLICT', '凭证不匹配'); row.status = 'ready'; return this.ready(row); }
  async claimReconcile(a: AgentAssetAccess, intentId: string): Promise<AgentReconcileClaim | AgentReadyAsset> { const row = this.records.get(intentId)!; this.owned(a, row); return row.status === 'ready' ? this.ready(row) : row as AgentReconcileClaim; }
  async claimRead(a: AgentAssetAccess, intentId: string): Promise<AgentReadClaim> { const row = this.records.get(intentId); if (!row) throw new AgentAssetServiceError(404, 'NOT_FOUND', '不存在'); this.owned(a, row); if (row.status !== 'ready') throw new AgentAssetServiceError(409, 'CONFLICT', '未就绪'); return this.ready(row); }
  async markArchiveFailed(a: AgentAssetAccess, intentId: string) { const row = this.records.get(intentId)!; this.owned(a, row); row.status = 'archive_failed'; }
  async claimDelete(a: AgentAssetAccess, intentId: string, now: Date): Promise<AgentDeleteClaim> { const row = this.records.get(intentId)!; this.owned(a, row); if (row.status !== 'ready' || row.deleting || row.activeReferences > 0 || (row.retentionUntil && row.retentionUntil > now)) throw new AgentAssetServiceError(409, 'CONFLICT', '资产正在使用'); row.deleting = true; return { intentId, assetId: row.assetId, objectKey: row.objectKey, workspaceId: row.workspaceId, ownerUserId: row.ownerUserId }; }
  async completeDelete(a: AgentAssetAccess, claim: AgentDeleteClaim) { const row = this.records.get(claim.intentId)!; this.owned(a, row); row.deleted = true; row.deleting = false; }
  async markDeleteFailed(a: AgentAssetAccess, claim: AgentDeleteClaim) { const row = this.records.get(claim.intentId)!; this.owned(a, row); row.deleting = false; }
}

class MemoryStorage implements StorageService {
  objects = new Map<string, { bytes: Buffer; mime: string; etag: string }>(); deleteGate: Promise<void> | null = null;
  async ready() {}
  async put(key: string, body: Readable, mime: string): Promise<ObjectInfo> { const chunks: Buffer[] = []; for await (const chunk of body) chunks.push(Buffer.from(chunk)); const bytes = Buffer.concat(chunks); this.objects.set(key, { bytes, mime, etag: `etag-${bytes.length}` }); return { size: bytes.length, mime, etag: `etag-${bytes.length}` }; }
  async head(key: string) { const item = this.objects.get(key); if (!item) throw new Error('not found'); return { size: item.bytes.length, mime: item.mime, etag: item.etag }; }
  async read(key: string) { const item = this.objects.get(key); if (!item) throw new Error('not found'); return { body: Readable.from([item.bytes]), size: item.bytes.length, mime: item.mime, etag: item.etag }; }
  async delete(key: string) { if (this.deleteGate) await this.deleteGate; this.objects.delete(key); }
  close() {}
}

function zip(entries: Array<{ name: string; data: Buffer; externalAttributes?: number; reportedSize?: number }>) {
  const locals: Buffer[] = [], centrals: Buffer[] = []; let offset = 0;
  for (const entry of entries) {
    const name = Buffer.from(entry.name), size = entry.reportedSize ?? entry.data.length;
    const local = Buffer.alloc(30); local.writeUInt32LE(0x04034b50, 0); local.writeUInt16LE(20, 4); local.writeUInt32LE(entry.data.length, 18); local.writeUInt32LE(size, 22); local.writeUInt16LE(name.length, 26);
    locals.push(local, name, entry.data);
    const central = Buffer.alloc(46); central.writeUInt32LE(0x02014b50, 0); central.writeUInt16LE(0x0314, 4); central.writeUInt16LE(20, 6); central.writeUInt32LE(entry.data.length, 20); central.writeUInt32LE(size, 24); central.writeUInt16LE(name.length, 28); central.writeUInt32LE((entry.externalAttributes ?? 0) >>> 0, 38); central.writeUInt32LE(offset, 42);
    centrals.push(central, name); offset += local.length + name.length + entry.data.length;
  }
  const centralBytes = Buffer.concat(centrals), eocd = Buffer.alloc(22); eocd.writeUInt32LE(0x06054b50, 0); eocd.writeUInt16LE(entries.length, 8); eocd.writeUInt16LE(entries.length, 10); eocd.writeUInt32LE(centralBytes.length, 12); eocd.writeUInt32LE(offset, 16);
  return Buffer.concat([...locals, centralBytes, eocd]);
}

describe('Agent 资产服务合同', () => {
  it('reserve → upload → finalize → read 完整闭环，重复 finalize 返回同一资产', async () => {
    const repository = new MemoryRepository(), storage = new MemoryStorage(), service = new AgentAssetService(repository, storage);
    const reservation = await service.reserve(access(), input()); const receipt = await service.upload(access(), reservation.intentId, json);
    const first = await service.finalize(access(), receipt), second = await service.finalize(access(), receipt);
    expect(second).toEqual(first); const opened = await service.read(access(), reservation.intentId); const chunks: Buffer[] = []; for await (const chunk of opened.body) chunks.push(Buffer.from(chunk)); expect(Buffer.concat(chunks)).toEqual(json);
  });

  it('对象写成功但 DB 失败保留可对账状态，不重新生成对象', async () => {
    const repository = new MemoryRepository(), storage = new MemoryStorage(), service = new AgentAssetService(repository, storage);
    const reservation = await service.reserve(access(), input()); repository.failRecordStoredOnce = true;
    await expect(service.upload(access(), reservation.intentId, json)).rejects.toMatchObject({ code: 'PERSISTENCE_PENDING', statusCode: 503 });
    expect(storage.objects.size).toBe(1); const ready = await service.reconcile(access(), reservation.intentId); expect(ready.status).toBe('ready'); expect(storage.objects.size).toBe(1);
  });

  it('幂等异摘要、错误 MIME 与跨 owner 均拒绝', async () => {
    const repository = new MemoryRepository(), service = new AgentAssetService(repository, new MemoryStorage()); await service.reserve(access(), input());
    await expect(service.reserve(access(), input({ requestHash: 'b'.repeat(64) }))).rejects.toMatchObject({ statusCode: 409 });
    await expect(service.reserve(access(), input({ outputKey: 'other', mimeType: 'text/html' }))).rejects.toThrow('MIME');
    await expect(service.reserve(access(id(7)), input())).rejects.toMatchObject({ statusCode: 404 });
  });

  it('删除事务拒绝活动引用，并发删除只有一个 claim 成功', async () => {
    const repository = new MemoryRepository(), storage = new MemoryStorage(), service = new AgentAssetService(repository, storage); const reservation = await service.reserve(access(), input()); const receipt = await service.upload(access(), reservation.intentId, json); await service.finalize(access(), receipt);
    await expect(service.read(access(id(7)), reservation.intentId)).rejects.toMatchObject({ statusCode: 404 });
    repository.records.get(reservation.intentId)!.activeReferences = 1; await expect(service.delete(access(), reservation.intentId)).rejects.toMatchObject({ statusCode: 409 }); repository.records.get(reservation.intentId)!.activeReferences = 0;
    repository.records.get(reservation.intentId)!.retentionUntil = new Date('2099-01-01'); await expect(service.delete(access(), reservation.intentId)).rejects.toMatchObject({ statusCode: 409 }); repository.records.get(reservation.intentId)!.retentionUntil = null;
    let release!: () => void; storage.deleteGate = new Promise(resolve => { release = resolve; }); const first = service.delete(access(), reservation.intentId); await Promise.resolve(); await Promise.resolve(); await expect(service.delete(access(), reservation.intentId)).rejects.toMatchObject({ statusCode: 409 }); release(); await expect(first).resolves.toEqual({ intentId: reservation.intentId, status: 'deleted' });
  });
});

describe('Agent 内容级安全校验', () => {
  it('验证 JSONL、Markdown UTF-8 和检查点结构', () => {
    expect(validateAgentAssetContent('context_snapshot_jsonl', Buffer.from('{"a":1}\n{"b":2}\n')).entryCount).toBe(2);
    expect(() => validateAgentAssetContent('report_markdown', Buffer.from([0xff]))).toThrow('UTF-8');
    expect(() => validateAgentAssetContent('checkpoint_json', Buffer.from('{"schemaVersion":"1"}'))).toThrow('resumability');
  });

  it('Skill ZIP 接受受控包并拒绝路径穿越、软链接和异常压缩比', () => {
    expect(validateAgentAssetContent('skill_package_zip', zip([{ name: 'SKILL.md', data: Buffer.from('# Skill') }])).entryCount).toBe(1);
    expect(() => validateAgentAssetContent('skill_package_zip', zip([{ name: 'SKILL.md', data: Buffer.from('# Skill') }, { name: '../secret', data: Buffer.from('x') }]))).toThrow('路径穿越');
    expect(() => validateAgentAssetContent('skill_package_zip', zip([{ name: 'SKILL.md', data: Buffer.from('# Skill') }, { name: 'link', data: Buffer.from('target'), externalAttributes: (0o120777 << 16) >>> 0 }]))).toThrow('软链接');
    expect(() => validateAgentAssetContent('skill_package_zip', zip([{ name: 'SKILL.md', data: Buffer.from('# Skill') }, { name: 'bomb.bin', data: Buffer.from('x'), reportedSize: 2 * 1024 * 1024 }]))).toThrow('压缩比');
  });
});
