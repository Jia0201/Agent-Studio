import { createHash } from 'node:crypto';
import { Readable } from 'node:stream';
import type { StorageService } from './storage';
import {
  AGENT_ASSET_PURPOSE_RULES,
  AgentAssetContractError,
  type AgentArtifactIntentInput,
  type AgentAssetPurpose,
  validateAgentArtifactIntent,
} from './agent-assets';
import { AgentContentError, validateAgentAssetContent } from './agent-asset-content';

export type AgentAssetAction = 'reserve' | 'upload' | 'finalize' | 'read' | 'delete' | 'reconcile';
export type AgentAssetGrant = {
  id: string;
  revision: number;
  actions: readonly AgentAssetAction[];
  expiresAt: Date;
  revokedAt: Date | null;
};
export type AgentAssetAccess = { workspaceId: string; ownerUserId: string; grant: AgentAssetGrant };
export type AgentAssetStatus = 'pending' | 'uploading' | 'ready' | 'archive_failed';

export type AgentAssetReservation = {
  intentId: string;
  assetId: string;
  workspaceId: string;
  ownerUserId: string;
  purpose: AgentAssetPurpose;
  requestHash: string;
  mimeType: string;
  sizeBytes: number;
  objectKey: string;
  status: AgentAssetStatus;
};

export type AgentStoredReceipt = {
  intentId: string;
  assetId: string;
  requestHash: string;
  contentHash: string;
  sizeBytes: number;
  mimeType: string;
  objectKey: string;
  etag: string | null;
};

export type AgentReadyAsset = AgentStoredReceipt & { status: 'ready'; workspaceId: string; ownerUserId: string };
export type AgentReadClaim = AgentReadyAsset;
export type AgentDeleteClaim = { intentId: string; assetId: string; objectKey: string; workspaceId: string; ownerUserId: string };
export type AgentReconcileClaim = Omit<AgentAssetReservation, 'status'> & { status: 'pending' | 'uploading' | 'archive_failed' };

/**
 * Repository 的 claim/finalize/delete 方法必须各自在单个 MySQL 事务中完成：
 * 锁 intent+artifact、校验 workspace/owner/grant revision、状态、活动引用和保留期，再做条件更新。
 * 该接口刻意不伪装 MySQL 与对象存储存在跨系统事务。
 */
export interface AgentAssetRepository {
  reserve(access: AgentAssetAccess, input: ReturnType<typeof validateAgentArtifactIntent>): Promise<AgentAssetReservation>;
  claimUpload(access: AgentAssetAccess, intentId: string): Promise<AgentAssetReservation>;
  recordStored(access: AgentAssetAccess, receipt: AgentStoredReceipt): Promise<void>;
  finalizeReady(access: AgentAssetAccess, receipt: AgentStoredReceipt): Promise<AgentReadyAsset>;
  claimReconcile(access: AgentAssetAccess, intentId: string): Promise<AgentReconcileClaim | AgentReadyAsset>;
  claimRead(access: AgentAssetAccess, intentId: string): Promise<AgentReadClaim>;
  markArchiveFailed(access: AgentAssetAccess, intentId: string, safeError: string): Promise<void>;
  claimDelete(access: AgentAssetAccess, intentId: string, now: Date): Promise<AgentDeleteClaim>;
  completeDelete(access: AgentAssetAccess, claim: AgentDeleteClaim): Promise<void>;
  markDeleteFailed(access: AgentAssetAccess, claim: AgentDeleteClaim, safeError: string): Promise<void>;
}

export class AgentAssetServiceError extends Error {
  constructor(
    public readonly statusCode: number,
    public readonly code: 'FORBIDDEN' | 'NOT_FOUND' | 'CONFLICT' | 'STORAGE_UNAVAILABLE' | 'PERSISTENCE_PENDING',
    message: string,
    public readonly retryable = false,
  ) {
    super(message);
    this.name = 'AgentAssetServiceError';
  }
}

const assertGrant = (access: AgentAssetAccess, action: AgentAssetAction, now = new Date()) => {
  if (access.grant.revokedAt || access.grant.expiresAt <= now || !access.grant.actions.includes(action)) {
    throw new AgentAssetServiceError(403, 'FORBIDDEN', 'Agent 资产授权不可用');
  }
};
const sameOwner = (access: AgentAssetAccess, row: { workspaceId: string; ownerUserId: string }) => {
  if (row.workspaceId !== access.workspaceId || row.ownerUserId !== access.ownerUserId) {
    throw new AgentAssetServiceError(404, 'NOT_FOUND', 'Agent 资产不存在');
  }
};
const hash = (bytes: Buffer) => createHash('sha256').update(bytes).digest('hex');
const safeError = (error: unknown) => error instanceof AgentContentError || error instanceof AgentAssetContractError ? error.message : 'Agent 资产处理失败';

async function readBounded(stream: Readable, maxBytes: number): Promise<Buffer> {
  const chunks: Buffer[] = []; let size = 0;
  for await (const chunk of stream) {
    const bytes = Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk); size += bytes.length;
    if (size > maxBytes) { stream.destroy(); throw new AgentContentError('对象内容超过用途限制'); }
    chunks.push(bytes);
  }
  return Buffer.concat(chunks);
}

export class AgentAssetService {
  constructor(private readonly repository: AgentAssetRepository, private readonly storage: StorageService) {}

  async reserve(access: AgentAssetAccess, input: AgentArtifactIntentInput): Promise<AgentAssetReservation> {
    assertGrant(access, 'reserve');
    if (access.workspaceId !== input.workspaceId || access.ownerUserId !== input.ownerUserId) throw new AgentAssetServiceError(404, 'NOT_FOUND', 'Agent 资产归属不匹配');
    const reservation = await this.repository.reserve(access, validateAgentArtifactIntent(input));
    sameOwner(access, reservation);
    if (reservation.requestHash !== input.requestHash) throw new AgentAssetServiceError(409, 'CONFLICT', '幂等身份对应了不同请求摘要');
    return reservation;
  }

  async upload(access: AgentAssetAccess, intentId: string, bytes: Buffer): Promise<AgentStoredReceipt> {
    assertGrant(access, 'upload');
    const claim = await this.repository.claimUpload(access, intentId); sameOwner(access, claim);
    const rule = AGENT_ASSET_PURPOSE_RULES[claim.purpose];
    try {
      if (bytes.length !== claim.sizeBytes || bytes.length > rule.maxBytes) throw new AgentContentError('上传内容大小与资产意图不一致');
      validateAgentAssetContent(claim.purpose, bytes);
      const contentHash = hash(bytes);
      const stored = await this.storage.put(claim.objectKey, Readable.from([bytes]), claim.mimeType);
      if (stored.size !== bytes.length || (stored.mime && stored.mime !== claim.mimeType)) throw new AgentAssetServiceError(503, 'STORAGE_UNAVAILABLE', '对象存储返回的大小或类型不一致', true);
      const receipt: AgentStoredReceipt = { intentId, assetId: claim.assetId, requestHash: claim.requestHash, contentHash, sizeBytes: bytes.length, mimeType: claim.mimeType, objectKey: claim.objectKey, etag: stored.etag };
      try { await this.repository.recordStored(access, receipt); }
      catch { throw new AgentAssetServiceError(503, 'PERSISTENCE_PENDING', '对象已写入，数据库状态待对账', true); }
      return receipt;
    } catch (error) {
      if (!(error instanceof AgentAssetServiceError && error.code === 'PERSISTENCE_PENDING')) await this.repository.markArchiveFailed(access, intentId, safeError(error)).catch(() => {});
      throw error;
    }
  }

  async finalize(access: AgentAssetAccess, receipt: AgentStoredReceipt): Promise<AgentReadyAsset> {
    assertGrant(access, 'finalize');
    const result = await this.repository.finalizeReady(access, receipt); sameOwner(access, result);
    return result;
  }

  async reconcile(access: AgentAssetAccess, intentId: string): Promise<AgentReadyAsset> {
    assertGrant(access, 'reconcile');
    const claim = await this.repository.claimReconcile(access, intentId); sameOwner(access, claim);
    if (claim.status === 'ready') return claim;
    const rule = AGENT_ASSET_PURPOSE_RULES[claim.purpose];
    const opened = await this.storage.read(claim.objectKey);
    if (opened.mime && opened.mime !== claim.mimeType) { opened.body.destroy(); throw new AgentAssetServiceError(409, 'CONFLICT', '对象类型与资产意图不一致'); }
    const bytes = await readBounded(opened.body, rule.maxBytes);
    if (bytes.length !== claim.sizeBytes) throw new AgentAssetServiceError(409, 'CONFLICT', '对象大小与资产意图不一致');
    validateAgentAssetContent(claim.purpose, bytes);
    const receipt: AgentStoredReceipt = { intentId, assetId: claim.assetId, requestHash: claim.requestHash, contentHash: hash(bytes), sizeBytes: bytes.length, mimeType: claim.mimeType, objectKey: claim.objectKey, etag: opened.etag };
    try {
      await this.repository.recordStored(access, receipt);
      return await this.repository.finalizeReady(access, receipt);
    } catch (error) {
      if (error instanceof AgentAssetServiceError || error instanceof AgentContentError || error instanceof AgentAssetContractError) throw error;
      throw new AgentAssetServiceError(503, 'PERSISTENCE_PENDING', '对象已存在，数据库状态待对账', true);
    }
  }

  async read(access: AgentAssetAccess, intentId: string, range?: string) {
    assertGrant(access, 'read');
    const claim = await this.repository.claimRead(access, intentId); sameOwner(access, claim);
    return this.storage.read(claim.objectKey, range);
  }

  async delete(access: AgentAssetAccess, intentId: string, now = new Date()): Promise<{ intentId: string; status: 'deleted' }> {
    assertGrant(access, 'delete', now);
    const claim = await this.repository.claimDelete(access, intentId, now); sameOwner(access, claim);
    try {
      await this.storage.delete(claim.objectKey);
      await this.repository.completeDelete(access, claim);
      return { intentId, status: 'deleted' };
    } catch (error) {
      await this.repository.markDeleteFailed(access, claim, 'Agent 资产删除待对账').catch(() => {});
      throw error;
    }
  }
}
