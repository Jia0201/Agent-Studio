import { describe, expect, it } from 'vitest';
import {
  AGENT_ASSET_PURPOSE_RULES,
  AgentAssetContractError,
  assertAgentAssetDeletable,
  assertAgentAssetLinkable,
  resolveAgentArtifactReplay,
  validateAgentArtifactIntent,
} from '../../packages/domain/agent-assets';

const id = (suffix: string) => `10000000-0000-4000-8000-${suffix.padStart(12, '0')}`;
const base = {
  workspaceId: id('1'),
  ownerUserId: id('2'),
  scope: { type: 'run' as const, id: id('3') },
  producerOperationId: 'model-call:primary:1',
  outputKey: 'final.response',
  purpose: 'runtime_output_json' as const,
  requestHash: 'a'.repeat(64),
  mimeType: 'application/json',
  sizeBytes: 1024,
};

describe('Agent 资产用途与幂等合同', () => {
  it('C2 用途决定 MIME、类别、大小和结构校验器', () => {
    const result = validateAgentArtifactIntent(base);
    expect(result).toMatchObject({ scopeKey: `run:${id('3')}`, category: 'attachments', structuralValidator: 'json' });
    expect(AGENT_ASSET_PURPOSE_RULES.skill_package_zip.download).toBe('attachment');
  });

  it('C2 拒绝用途与 MIME 不符、超限和路径穿越输出键', () => {
    expect(() => validateAgentArtifactIntent({ ...base, mimeType: 'text/html' })).toThrow(AgentAssetContractError);
    expect(() => validateAgentArtifactIntent({ ...base, sizeBytes: AGENT_ASSET_PURPOSE_RULES.runtime_output_json.maxBytes + 1 })).toThrow('超出用途合同');
    expect(() => validateAgentArtifactIntent({ ...base, outputKey: '../result' })).toThrow('受控格式');
  });

  it('C3 相同身份同摘要复用，异摘要冲突', () => {
    expect(resolveAgentArtifactReplay(null, base.requestHash)).toBe('create');
    expect(resolveAgentArtifactReplay({ requestHash: base.requestHash, status: 'archive_failed', assetId: id('4') }, base.requestHash)).toBe('reuse');
    expect(() => resolveAgentArtifactReplay({ requestHash: base.requestHash, status: 'ready', assetId: id('4') }, 'b'.repeat(64))).toThrow('不同请求摘要');
  });

  it('C2 引用必须同 owner/workspace 且 ready，删除必须无活动引用和保留期', () => {
    const asset = { workspaceId: id('1'), accountId: id('2'), status: 'ready', deletedAt: null };
    expect(() => assertAgentAssetLinkable(asset, { workspaceId: id('1'), ownerUserId: id('2') })).not.toThrow();
    expect(() => assertAgentAssetLinkable({ ...asset, accountId: id('9') }, { workspaceId: id('1'), ownerUserId: id('2') })).toThrow('不属于');
    expect(() => assertAgentAssetDeletable(asset, 1)).toThrow('仍被引用');
    expect(() => assertAgentAssetDeletable(asset, 0, new Date('2026-01-01'), new Date('2027-01-01'))).toThrow('保留期');
    expect(() => assertAgentAssetDeletable(asset, 0)).not.toThrow();
  });
});
