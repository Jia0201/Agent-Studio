/** Skill workspaces: draft revisions and immutable published revisions are distinct. */
export type SkillWorkspaceStatus = 'draft' | 'published' | 'modified';
export interface SkillFile {path: string; contentBase64: string; sha256?: string; size?: number}
export interface SkillFileIndex {path: string; sha256: string; size: number; text: boolean}
export interface SkillDocument {
  name: string; description: string; files: SkillFile[];
  basePublishedRevision?: string; entrypoint?: string; pythonTarget?: 'py37'|'py38'|'py39'|'py310'|'py311'|'py312'|'py313'|'py314'; policyVersionId?: string;
}
export interface SkillWorkspaceLimits {maxFiles: 128; maxFileBytes: 1048576; maxTotalBytes: 2097152; maxImportBytes: 3200000; maxDefinitionBytes?: 8388608}
export interface SkillWorkspaceCapabilities {unifiedSkills?: true; binaryUpload: true; zipImport: true; staticPython: 'configured'|'not_configured'; scriptExecution: boolean; runtimeAttachments: boolean}
export interface SkillWorkspaceSummary {
  id: string; name: string; description: string; status: SkillWorkspaceStatus;
  /** UTC instant when the Skill was first created, independent of revision time. */
  createdAt: string;
  draftRevision: string; publishedRevision: string; scope: 'personal'; canEdit: boolean;
}
export interface SkillDeletion {ok: true}
export interface SkillWorkspaceDetail extends SkillDocument {
  readonly packageHash?: string;
  id: string; draftRevision: string; publishedRevision: string; basePublishedRevision: string; contentDigest: string; status: SkillWorkspaceStatus;
  canEdit: boolean; limits: SkillWorkspaceLimits; capabilities: SkillWorkspaceCapabilities;
}
export interface SkillWorkspacePage {items: SkillWorkspaceSummary[]; page: number; pageSize: 12|24|48|10|20|50|100; total: number; limits: SkillWorkspaceLimits; capabilities: SkillWorkspaceCapabilities}
export interface SkillDraftSaved {id: string; draftRevision: string; publishedRevision: string; contentDigest: string; status: SkillWorkspaceStatus}
export interface SkillDiagnostic {path: string; line: number; column: number; rule: string; severity: 'error'|'warning'; message: string}
export interface SkillValidation {contentDigest: string; ruleSet: 'studio-skill/1'; ruffVersion: '0.14.3'; issues: SkillDiagnostic[]; valid: boolean; runtimeVerified: false}
export interface SkillFormatCandidate {path: string; contentDigest: string; before: string; after: string; diff: string; changed: boolean; applied: false; ruffVersion: '0.14.3'}
export interface SkillImportSource {format: 'json'|'zip'; contentBase64: string}
export interface SkillImportPreview {previewDigest: string; contentDigest: string; files: SkillFileIndex[]; conflicts: string[]; limits: SkillWorkspaceLimits; validation: SkillValidation}
export interface SkillImportDecision {path: string; action: 'replace'|'rename'|'skip'; targetPath?: string}
export interface SkillImportApply extends SkillImportSource {expectedRevision: string; basePublishedRevision?: string; previewDigest: string; decisions: SkillImportDecision[]}
export interface SkillPublication {id: string; versionId: string; version: string; draftRevision: string; contentDigest: string; status: 'published'}
/** Base /api/skill-workspaces. Every mutation uses Idempotency-Key (1..64 alphanumeric/_/-).
 * GET /?page=1&pageSize=12&search= -> SkillWorkspacePage
 * DELETE /:id with If-Match: "<draftRevision>:<publishedRevision>" -> SkillDeletion.
 * Use "0" for the missing side. Conflicts and SKILL_IN_USE leave both records intact.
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

/** Agent proposals are previews. A separate workspace save and publish are required. */
export interface SkillMaterial {name: string; content: string}
export interface SkillBuilderTurn {input: string; reply: string}
export type SkillDraftMode = 'auto'|'smart'|'step';
export type SkillDecision = 'approve'|'reject';
export interface SkillBuilderRequest {
  mode?: SkillDraftMode;
  deploymentId: string;
  /** One ID per editor conversation and selected model. Never a runtime session ID. */
  conversationId?: string;
  input: string;
  materials?: SkillMaterial[];
  history?: SkillBuilderTurn[];
  source?: {id: string; contentDigest: string};
  draft?: SkillDocument;
}
export interface SkillBuilderRecord {
  materials?: number; files?: number;
  step: 'accepted'|'context'|'runtime'|'submitted'|'model'|'load_skill'|'read_text'|'write_text'|'reply'|'sandbox_closed'|'session_retained'|'exported'|'validated';
  at: string;
  environment?: 'execution'|'sandbox';
  runner?: 'harness';
}
/** Public root events shared with the home builder. Sequence numbers are decimal strings. */
export interface BuilderAgentStep {
  step: 'agent';
  seq: string;
  at: string;
  kind: 'model_start' | 'model_end' | 'tool_start' | 'tool_end';
  tool?: 'studio_read_text' | 'studio_write_text' | 'load_skill_through_path'
    | 'studio_list_skills' | 'studio_list_mcp' | 'studio_list_prompts' | 'studio_list_models'
    | 'studio_list_cards' | 'studio_list_knowledge';
  iteration?: number;
  failed?: boolean;
}
export interface SkillBuilderReply {
  mode?: SkillDraftMode;
  state?: 'answered'|'pending'|'applied'|'approved'|'rejected';
  pendingDocument?: SkillDocument;
  requestKey: string;
  reply: string;
  document?: SkillDocument;
  records: SkillBuilderRecord[];
  agentSteps: BuilderAgentStep[];
  environment: 'execution'|'sandbox';
  runner: 'harness';
  runId?: string;
  generatedFiles?: {id: string; name: string; size: number; sha256: string}[];
  tools: string[];
  scripts: string[];
}
export type SkillPreviewPatch =
  | {field:'name'|'description'; value:string}
  | {path:string; text:string; complete:boolean};
export type SkillBuilderEvent =
  | {type:'preview'; patch:SkillPreviewPatch}
  | {type:'progress'; record:SkillBuilderRecord | BuilderAgentStep}
  | {type:'delta'; text:string}
  | {type:'done'; result:SkillBuilderReply}
  | {type:'error'; status:number; error:string};
export interface SkillSandboxRequest {
  expectedRevision: string;
  contentDigest: string;
  input: Record<string, unknown>;
}
export interface SkillSandboxReceipt {
  operationId: string;
  status: 'succeeded';
  contentDigest: string;
  packageHash: string;
  output: string;
}
/** Writes and sandbox runs use Idempotency-Key. Unknown outcomes use read-only reconciliation.
 * POST /api/skill-builder/generate SkillBuilderRequest -> SkillBuilderReply
 * Accept: text/event-stream on generate -> SkillBuilderEvent sequence, terminal done.result or error.
 * POST /api/skill-workspaces/sandbox-preview/validate {document:SkillDocument} -> SkillPreviewValidation (read only)
 * POST /api/skill-workspaces/sandbox-preview SkillSandboxPreviewRequest -> SkillSandboxReceipt
 * GET /api/skill-workspaces/sandbox-preview/{key} -> SkillSandboxReceipt
 * GET /api/skill-builder/requests/{key} -> SkillBuilderReply
 * POST /api/skill-builder/requests/{key}/decision {action: SkillDecision} -> SkillBuilderReply
 * POST /api/skill-workspaces/{id}/sandbox-run SkillSandboxRequest -> SkillSandboxReceipt
 * GET /api/skill-workspaces/{id}/sandbox-run/{key} -> SkillSandboxReceipt
 * GET /api/skill-workspaces/requests/{key}?action=create -> SkillDraftSaved
 * GET /api/skill-workspaces/requests/{key}?action=save&id={id} -> SkillDraftSaved
 * GET /api/skill-workspaces/requests/{key}?action=publish&id={id} -> SkillPublication
 * Scope is the authenticated user in the current tenant and workspace. Missing receipts
 * are not evidence of failed delivery. scriptExecution only describes deployment configuration.
 */

/** A personal scratch run never changes the Skill or its release authorization. */
export interface SkillPreviewValidation extends SkillValidation { packageHash: string }
export interface SkillSandboxPreviewRequest {
  document: SkillDocument;
  input: Record<string, unknown>;
}
