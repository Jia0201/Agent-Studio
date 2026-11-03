/** Skill workspaces: draft revisions and immutable published revisions are distinct. */
export type SkillType = 'instruction' | 'script';
export type SkillWorkspaceStatus = 'draft' | 'published' | 'modified';
export interface SkillFile {path: string; contentBase64: string; sha256?: string; size?: number}
export interface SkillFileIndex {path: string; sha256: string; size: number; text: boolean}
export interface SkillDocument {
  name: string; description: string; skillType: SkillType; files: SkillFile[];
  basePublishedRevision?: string; entrypoint?: string; pythonTarget?: 'py37'|'py38'|'py39'|'py310'|'py311'|'py312'|'py313'|'py314'; policyVersionId?: string;
}
export interface SkillWorkspaceLimits {maxFiles: 128; maxFileBytes: 1048576; maxTotalBytes: 2097152; maxImportBytes: 3200000; maxDefinitionBytes?: 8388608}
export interface SkillWorkspaceCapabilities {binaryUpload: true; zipImport: true; staticPython: 'configured'|'not_configured'; scriptExecution: false; runtimeAttachments: boolean}
export interface SkillWorkspaceSummary {
  id: string; name: string; description: string; skillType: SkillType; status: SkillWorkspaceStatus;
  draftRevision: string; publishedRevision: string; scope: 'personal'; canEdit: boolean;
}
export interface SkillWorkspaceDetail extends SkillDocument {
  id: string; draftRevision: string; publishedRevision: string; basePublishedRevision: string; contentDigest: string; status: SkillWorkspaceStatus;
  canEdit: boolean; limits: SkillWorkspaceLimits; capabilities: SkillWorkspaceCapabilities;
}
export interface SkillWorkspacePage {items: SkillWorkspaceSummary[]; page: number; pageSize: 12|24|48; total: number; limits: SkillWorkspaceLimits; capabilities: SkillWorkspaceCapabilities}
export interface SkillDraftSaved {id: string; draftRevision: string; publishedRevision: string; contentDigest: string; status: SkillWorkspaceStatus}
export interface SkillDiagnostic {path: string; line: number; column: number; rule: string; severity: 'error'|'warning'; message: string}
export interface SkillValidation {contentDigest: string; ruleSet: 'studio-skill/1'; ruffVersion: '0.14.3'; issues: SkillDiagnostic[]; valid: boolean; runtimeVerified: false}
export interface SkillFormatCandidate {path: string; contentDigest: string; before: string; after: string; diff: string; changed: boolean; applied: false; ruffVersion: '0.14.3'}
export interface SkillImportSource {format: 'json'|'zip'; contentBase64: string}
export interface SkillImportPreview {previewDigest: string; contentDigest: string; files: SkillFileIndex[]; conflicts: string[]; limits: SkillWorkspaceLimits; validation: SkillValidation}
export interface SkillImportDecision {path: string; action: 'replace'|'rename'|'skip'; targetPath?: string}
export interface SkillImportApply extends SkillImportSource {expectedRevision: string; basePublishedRevision?: string; previewDigest: string; decisions: SkillImportDecision[]}
export interface SkillPublication {id: string; versionId: string; version: string; draftRevision: string; contentDigest: string; status: 'published'; executionMode: 'instruction_only'}
/** Base /api/skill-workspaces. Every mutation uses Idempotency-Key (1..64 alphanumeric/_/-).
 * GET /?page=1&pageSize=12&search=&type=all|instruction|script -> SkillWorkspacePage
 * POST / SkillDocument -> SkillDraftSaved; PUT /:id SkillDocument & {expectedRevision:string} -> SkillDraftSaved
 * When expectedRevision="0" on an existing published Skill, PUT/import-apply/files MUST carry basePublishedRevision from the viewed detail.
 * GET /:id -> SkillWorkspaceDetail; GET /:id/versions; GET /:id/versions/:revision -> readOnly SkillDocument
 * GET /:id/export or /:id/versions/:revision/export -> reimportable JSON files; excludes IDs, permissions and policy reference.
 * POST /:id/validate {contentDigest} -> SkillValidation
 * POST /:id/format {contentDigest,path} -> SkillFormatCandidate; apply by PUT full draft, not implicit mutation.
 * POST /:id/files {expectedRevision,path,contentBase64,action?,targetPath?} -> SkillDraftSaved
 * POST /:id/import-preview SkillImportSource -> SkillImportPreview; no mutation.
 * POST /:id/import-apply SkillImportApply -> SkillDraftSaved
 * POST /:id/publish {expectedRevision,contentDigest} -> SkillPublication; revalidates saved content.
 * Binary content stays canonical Base64; never decode with a text decoder unless user selected a text file.
 * Paths must be relative, nonhidden, no parent/current segments, backslashes, empty components or ':' .
 * Import ignores package IDs, permissions, publication state and execution-policy metadata.
 */
