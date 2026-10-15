export const AGENT_ASSET_CONTRACT_VERSION = 'agent-asset/0.1.0' as const;

export type AgentAssetPurpose =
  | 'runtime_output_json'
  | 'context_snapshot_jsonl'
  | 'checkpoint_json'
  | 'skill_package_zip'
  | 'report_markdown'
  | 'resource_text';

export type AgentAssetPurposeRule = {
  category: 'attachments';
  mimeTypes: readonly string[];
  maxBytes: number;
  encoding: 'utf-8' | 'binary';
  download: 'attachment' | 'safe_text';
  structuralValidator: 'json' | 'jsonl' | 'checkpoint' | 'skill_zip' | 'markdown' | 'text';
};

export const AGENT_ASSET_PURPOSE_RULES: Readonly<Record<AgentAssetPurpose, AgentAssetPurposeRule>> = Object.freeze({
  runtime_output_json: { category: 'attachments', mimeTypes: ['application/json'], maxBytes: 8 * 1024 * 1024, encoding: 'utf-8', download: 'attachment', structuralValidator: 'json' },
  context_snapshot_jsonl: { category: 'attachments', mimeTypes: ['application/x-ndjson', 'application/jsonl'], maxBytes: 32 * 1024 * 1024, encoding: 'utf-8', download: 'attachment', structuralValidator: 'jsonl' },
  checkpoint_json: { category: 'attachments', mimeTypes: ['application/json'], maxBytes: 16 * 1024 * 1024, encoding: 'utf-8', download: 'attachment', structuralValidator: 'checkpoint' },
  skill_package_zip: { category: 'attachments', mimeTypes: ['application/zip'], maxBytes: 32 * 1024 * 1024, encoding: 'binary', download: 'attachment', structuralValidator: 'skill_zip' },
  report_markdown: { category: 'attachments', mimeTypes: ['text/markdown', 'text/plain'], maxBytes: 4 * 1024 * 1024, encoding: 'utf-8', download: 'safe_text', structuralValidator: 'markdown' },
  resource_text: { category: 'attachments', mimeTypes: ['text/plain'], maxBytes: 4 * 1024 * 1024, encoding: 'utf-8', download: 'safe_text', structuralValidator: 'text' },
});

export class AgentAssetContractError extends Error {
  constructor(public readonly code: 'INVALID_INTENT' | 'IDEMPOTENCY_CONFLICT' | 'ASSET_NOT_READY' | 'ASSET_SCOPE_MISMATCH' | 'ASSET_IN_USE', message: string) {
    super(message);
    this.name = 'AgentAssetContractError';
  }
}

const uuid = /^[0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i;
const sha256 = /^[a-f0-9]{64}$/;
const operationKey = /^[A-Za-z0-9][A-Za-z0-9._:/-]{0,159}$/;

export type AgentArtifactIntentInput = {
  workspaceId: string;
  ownerUserId: string;
  scope: { type: 'run'; id: string } | { type: 'resource_version'; id: string };
  producerOperationId: string;
  outputKey: string;
  purpose: AgentAssetPurpose;
  requestHash: string;
  mimeType: string;
  sizeBytes: number;
};

export type ValidatedAgentArtifactIntent = AgentArtifactIntentInput & {
  scopeKey: string;
  category: 'attachments';
  structuralValidator: AgentAssetPurposeRule['structuralValidator'];
};

export function validateAgentArtifactIntent(input: AgentArtifactIntentInput): ValidatedAgentArtifactIntent {
  if (!uuid.test(input.workspaceId) || !uuid.test(input.ownerUserId) || !uuid.test(input.scope.id)) {
    throw new AgentAssetContractError('INVALID_INTENT', 'Agent 资产意图包含无效的归属标识');
  }
  if (!operationKey.test(input.producerOperationId) || !operationKey.test(input.outputKey) || input.outputKey.includes('..')) {
    throw new AgentAssetContractError('INVALID_INTENT', '生产操作或输出键不符合受控格式');
  }
  if (!sha256.test(input.requestHash)) throw new AgentAssetContractError('INVALID_INTENT', '请求摘要必须为 SHA-256');
  const rule = AGENT_ASSET_PURPOSE_RULES[input.purpose];
  if (!rule) throw new AgentAssetContractError('INVALID_INTENT', '未知 Agent 资产用途');
  if (!rule.mimeTypes.includes(input.mimeType)) throw new AgentAssetContractError('INVALID_INTENT', 'MIME 与 Agent 资产用途不匹配');
  if (!Number.isSafeInteger(input.sizeBytes) || input.sizeBytes < 0 || input.sizeBytes > rule.maxBytes) {
    throw new AgentAssetContractError('INVALID_INTENT', 'Agent 资产大小超出用途合同');
  }
  return { ...input, scopeKey: `${input.scope.type === 'run' ? 'run' : 'resource'}:${input.scope.id}`, category: rule.category, structuralValidator: rule.structuralValidator };
}

export type ExistingAgentArtifactIntent = {
  requestHash: string;
  status: 'pending' | 'uploading' | 'ready' | 'archive_failed' | 'conflict';
  assetId: string | null;
};

export function resolveAgentArtifactReplay(existing: ExistingAgentArtifactIntent | null, requestHash: string): 'create' | 'reuse' {
  if (!existing) return 'create';
  if (existing.requestHash !== requestHash) throw new AgentAssetContractError('IDEMPOTENCY_CONFLICT', '相同 Agent 资产身份对应了不同请求摘要');
  return 'reuse';
}

export type AgentAssetRecordForLink = {
  workspaceId: string;
  accountId: string | null;
  status: string;
  deletedAt: Date | null;
};

export function assertAgentAssetLinkable(asset: AgentAssetRecordForLink, scope: { workspaceId: string; ownerUserId: string }): void {
  if (asset.workspaceId !== scope.workspaceId || asset.accountId !== scope.ownerUserId) {
    throw new AgentAssetContractError('ASSET_SCOPE_MISMATCH', '资产不属于当前 Agent 归属范围');
  }
  if (asset.status !== 'ready' || asset.deletedAt) throw new AgentAssetContractError('ASSET_NOT_READY', '仅可引用 ready 且未删除的资产');
}

export function assertAgentAssetDeletable(asset: AgentAssetRecordForLink, activeReferenceCount: number, now = new Date(), retentionUntil?: Date | null): void {
  if (asset.status === 'uploading' || asset.status === 'deleting') throw new AgentAssetContractError('ASSET_IN_USE', '资产正处于上传或删除流程');
  if (!Number.isSafeInteger(activeReferenceCount) || activeReferenceCount < 0) throw new AgentAssetContractError('ASSET_IN_USE', '活动引用计数无效');
  if (activeReferenceCount > 0 || (retentionUntil && retentionUntil > now)) throw new AgentAssetContractError('ASSET_IN_USE', '资产仍被引用或处于保留期');
}
