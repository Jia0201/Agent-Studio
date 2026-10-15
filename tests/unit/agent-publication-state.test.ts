import { describe, expect, it } from 'vitest';
import { agentPublicationState } from '../../packages/domain/agent-publication-state';

const row = (resourceId: string, revision: number, currentRevision: number, manifest: Record<string, unknown>) => ({ resourceId, revision, currentRevision, manifest: { applicationId: 'app', ...manifest }, createdAt: new Date(1_000 * revision) });
const release = (id: string, snapshot: string) => row(id, 1, 1, { kind: 'agent-release', applicationVersionId: snapshot });
const activation = (revision: number, currentRevision: number, releaseId: string, previousReleaseId: string | null = null, configurationRevision?: number) => row('pointer', revision, currentRevision, { kind: 'agent-deployment', releaseId, previousReleaseId, configurationRevision });
describe('只将成功发布的智能体计为正式版本', () => {
  it('调试快照、尚未启用的发布记录都不占号', () => {
    const rows = [release('failed', 'debug1'), release('r1', 'snapshot9'), activation(1, 1, 'r1')];
    const state = agentPublicationState(rows, 'app', new Map([['snapshot9', 8]]));
    expect(state.versions.map(item => item.version)).toEqual([1]);
    expect(state.current).toMatchObject({ id: 'snapshot9', version: 1, configurationRevision: 8 });
    expect(state.activatedReleases.has('failed')).toBe(false);
  });
  it('两次发布、回退和重新启用的版本编号不变', () => {
    const rows = [release('r1', 's1'), release('r2', 's2'), activation(1, 3, 'r1', null, 2), activation(2, 3, 'r2', 'r1', 5), activation(3, 3, 'r1', 'r2', 2)];
    const state = agentPublicationState(rows, 'app', new Map());
    expect(state.versions.map(item => item.version)).toEqual([1, 2]);
    expect(state.current).toMatchObject({ version: 1, configurationRevision: 2 });
    expect(state.previousReleaseId).toBe('r2');
  });
  it('相同配置重新保存发布和 Runtime 更新不制造新版本', () => {
    const rows = [release('r1', 's1'), release('new-runtime', 's1'), activation(1, 2, 'r1', null, 2), activation(2, 2, 'new-runtime', null, 7)];
    const state = agentPublicationState(rows, 'app', new Map());
    expect(state.versions).toHaveLength(1);
    expect(state.current).toMatchObject({ version: 1, configurationRevision: 7, releaseId: 'new-runtime' });
    expect(state.activatedReleases.get('new-runtime')).toBe(1);
  });
  it('应用隔离并兼容不含新字段的旧发布历史', () => {
    const rows = [release('r1', 's1'), activation(1, 1, 'r1')];
    expect(agentPublicationState(rows, 'other-app', new Map()).versions).toEqual([]);
    expect(agentPublicationState(rows, 'app', new Map([['s1', 3]])).current?.configurationRevision).toBe(3);
    expect(rows[1].manifest).not.toHaveProperty('publishedVersion');
  });
});
