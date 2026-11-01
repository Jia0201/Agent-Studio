import { and, eq, isNull } from 'drizzle-orm';
import type { Database, Transaction } from '../database';
import * as t from '../database/schema';
import type { AgentApplicationScope } from './agent-applications';

type RecordRow = { resourceId: string; revision: number; currentRevision: number; manifest: Record<string, unknown>; createdAt: Date };
export type PublishedAgentVersion = { id: string; version: number; releaseId: string; publishedAt: string; configurationRevision: number };

/** Only successful activation records allocate public versions. Compilation and
 * failed publication attempts remain internal execution snapshots. Old records
 * are projected in activation order without rewriting historical evidence. */
export function agentPublicationState(rows: RecordRow[], applicationId: string, snapshotRevisions: Map<string, number>) {
  const releases = new Map(rows.filter(row => row.manifest.kind === 'agent-release' && row.manifest.applicationId === applicationId).map(row => [row.resourceId, row.manifest]));
  const activations = rows.filter(row => row.manifest.kind === 'agent-deployment' && row.manifest.applicationId === applicationId).sort((a, b) => a.revision - b.revision);
  const versions: PublishedAgentVersion[] = [];
  const activatedReleases = new Map<string, number>();
  let current: PublishedAgentVersion | undefined;
  let previousReleaseId: string | null = null;
  for (const row of activations) {
    const releaseId = String(row.manifest.releaseId), release = releases.get(releaseId);
    if (!release || typeof release.applicationVersionId !== 'string') continue;
    const id = release.applicationVersionId;
    let version = versions.find(item => item.id === id);
    const configurationRevision = typeof row.manifest.configurationRevision === 'number' ? row.manifest.configurationRevision : snapshotRevisions.get(id) ?? 0;
    if (!version) { version = { id, version: versions.length + 1, releaseId, publishedAt: row.createdAt.toISOString(), configurationRevision }; versions.push(version); }
    activatedReleases.set(releaseId, version.version);
    if (row.revision === row.currentRevision) {
      current = { ...version, releaseId, configurationRevision };
      previousReleaseId = typeof row.manifest.previousReleaseId === 'string' ? row.manifest.previousReleaseId : null;
    }
  }
  return { versions, current, previousReleaseId, activatedReleases };
}

export async function loadAgentPublicationStates(db: Database | Transaction, scope: AgentApplicationScope) {
  const rows = await db.select({ resourceId: t.agentResources.id, revision: t.agentResourceVersions.revision, currentRevision: t.agentResources.currentRevision, manifest: t.agentResourceVersions.manifest, createdAt: t.agentResourceVersions.createdAt })
    .from(t.agentResources).innerJoin(t.agentResourceVersions, eq(t.agentResourceVersions.resourceId, t.agentResources.id))
    .where(and(eq(t.agentResources.type, 'configuration'), eq(t.agentResources.workspaceId, scope.workspaceId), eq(t.agentResources.ownerUserId, scope.userId), eq(t.agentResourceVersions.workspaceId, scope.workspaceId), eq(t.agentResourceVersions.ownerUserId, scope.userId), isNull(t.agentResources.archivedAt)));
  const snapshots = await db.select({ id: t.agentApplicationVersions.id, revision: t.agentApplicationVersions.sourceDraftRevision }).from(t.agentApplicationVersions).where(and(eq(t.agentApplicationVersions.workspaceId, scope.workspaceId), eq(t.agentApplicationVersions.ownerUserId, scope.userId)));
  const revisions = new Map(snapshots.map(row => [row.id, row.revision]));
  return (applicationId: string) => agentPublicationState(rows, applicationId, revisions);
}
