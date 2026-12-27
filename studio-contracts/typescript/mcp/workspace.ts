import { z } from 'zod';
import configurationSchema from '../../schemas/mcp-workspace-configuration.schema.json';

/** Backend-owned MCP workspace contract. Revisions are decimal strings, never browser numbers. */
export type McpSourceType = 'remote_mcp' | 'http';
export type McpConfigurationStatus = 'draft' | 'published' | 'modified';
export type McpJson = null | boolean | number | string | McpJson[] | { [key: string]: McpJson };
export type McpSchema = { [key: string]: McpJson };
export interface McpCredentialRef { id: string; revision: string }
export type McpAuthentication = { type: 'none' } | { type: 'bearer'; credentialRef: McpCredentialRef } | { type: 'header'; headerName: string; credentialRef: McpCredentialRef };
export interface McpMapping { from: string; in: 'path' | 'query' | 'header' | 'body'; target: string }
export interface McpSuccessAssertion { from: string; operator: 'equals' | 'exists'; value?: McpJson }
export interface McpHttpToolDraft {
  name: string; title?: string; description?: string; enabled: boolean;
  inputSchema?: McpSchema; outputSchema?: McpSchema | null;
  request?: { method: 'GET' | 'POST' | 'PUT' | 'PATCH' | 'DELETE' | 'HEAD'; url: string; timeoutMs?: number };
  mappings?: McpMapping[];
  response?: { fields?: {name: string; from: string}[]; success: {statusCodes: number[]; assertions: McpSuccessAssertion[]} };
  authentication?: McpAuthentication;
}
export type McpWorkspaceConfiguration = {
  name: string; sourceType: 'remote_mcp'; connection?: {url: string; transport: 'streamable-http'};
  authentication?: McpAuthentication; tools: {name: string; enabled: boolean}[];
} | {
  name: string; sourceType: 'http'; authentication?: McpAuthentication; tools: McpHttpToolDraft[];
};
export interface McpWorkspaceCapabilities {
  create: boolean; edit: boolean; discover: boolean; test: boolean; publish: boolean;
  saveExample: boolean; generateOutput: boolean; applyOutput: boolean;
}
export interface McpWorkspaceLimits { maxTools: number; maxMappings: number; maxArgumentsBytes: number; maxExampleBytes: number }
export interface McpConnectionEvidence {
  status: 'not_checked' | 'connected' | 'failed' | 'configuration_validated';
  configurationDigest: string; observedAt?: string; catalogHash?: string; errorCode?: string; outdated: boolean;
}
/** DELETE /studio/mcp-workspaces/{id} requires If-Match and Idempotency-Key. */
export interface McpWorkspaceDeleteReceipt { deleted: true }
export interface McpWorkspaceSummary {
  id: string; name: string; sourceType: McpSourceType; status: McpConfigurationStatus;
  toolsEnabled: number; publishedVersion: string | null; createdAt: string; updatedAt: string;
  connection: McpConnectionEvidence;
}
export interface McpToolCatalog {
  hash: string; configurationDigest: string;
  tools: {name: string; title?: string; description?: string; inputSchema: McpSchema; outputSchema?: McpSchema | null; [key:string]: unknown}[];
}
export interface McpWorkspaceDetail {
  workspace: McpWorkspaceSummary;
  draft: { revision: string; configuration: McpWorkspaceConfiguration; configurationDigest: string };
  catalog: McpToolCatalog | null;
  publication: { version: string; resourceId: string; resourceRevision: string; configurationDigest: string; catalogHash: string; publishedAt: string } | null;
  capabilities: McpWorkspaceCapabilities; limits: McpWorkspaceLimits;
}
export interface McpWorkspacePage {
  items: McpWorkspaceSummary[]; total: number; page: number; pageSize: number;
  capabilities: McpWorkspaceCapabilities; limits: McpWorkspaceLimits;
}
export interface McpWorkspaceTestRequest { expectedRevision: string; tool: string; arguments: { [key:string]: McpJson } }
export interface McpWorkspaceTestReceipt {
  operationId: string; state: 'completed' | 'unknown' | 'failed'; errorCode?: string; dispatchStatus?: 'not_dispatched'; tool: string; configurationDigest: string;
  configurationRevision: string; catalogHash?: string; outdated: boolean; startedAt?: string; completedAt?: string;
  arguments?: { [key:string]: McpJson }; result?: {isError?: boolean; content?: unknown[]; structuredContent?: unknown};
}
export interface McpWorkspaceUnknownResult { error: 'TOOL_RESULT_UNKNOWN'; operationId: string; state: 'unknown'; configurationRevision: string; configurationDigest: string }
/** Unknown results must be read by this operationId; never create a new operation merely to retry. */
export interface McpOutputCandidate { id: string; tool: string; operationId: string; configurationDigest: string; schema: McpSchema; existingSchema: McpSchema | null; applicable: boolean; applyMode: 'definition' | 'supplement'; warnings: string[] }

/** /api/studio/mcp-workspaces. Every mutation requires Idempotency-Key. */
export interface McpWorkspaceRevisionRequest { expectedRevision: string }
/** POST collection and PATCH /:id accept the configuration directly. PATCH requires If-Match: revision. */
export type McpWorkspaceSaveRequest = McpWorkspaceConfiguration;
export interface McpWorkspaceExampleRequest extends McpWorkspaceRevisionRequest { operationId: string }
export interface McpWorkspaceExample {
  id: string; tool: string; operationId: string; configurationDigest: string;
  configurationRevision: string; data: McpJson; createdAt: string;
}
/** POST /:id/output-candidates; only a completed, successful actual operation is eligible. */
export type McpWorkspaceOutputRequest = McpWorkspaceExampleRequest;
/** POST /:id/apply-output. Caller must explicitly confirm the candidate schema. */
export interface McpWorkspaceApplyOutputRequest extends McpWorkspaceRevisionRequest { candidateId: string; schema: McpSchema }
export interface McpWorkspaceTestPage { items: McpWorkspaceTestReceipt[]; nextCursor: string }
/** Remote schema supplements are private platform metadata and never overwrite upstream catalog schemas. */
export interface McpWorkspaceDetail { platformOutputSchemas?: Record<string, McpSchema> }
/** GET collection query: search/sourceType/status/page/pageSize (default 12, maximum 100, no implicit polling). */
export interface McpWorkspaceListQuery { search?: string; sourceType?: McpSourceType; status?: McpConfigurationStatus; page?: number; pageSize?: number }
/** GET /:id/test-calls?requestKey=<original-key> returns a single receipt, never a page.
 * A 404 is not proof that upstream execution did not happen; never auto-replay the write. */
export interface McpWorkspaceRequestLookup { requestKey: string }
export interface McpWorkspaceExport {
  formatVersion: 'mcp-workspace-template/1';
  /** Template only: credential references are removed; rebind before validating/importing. */
  mcpConfigurationTemplate: McpSchema;
  requiredCredentialBindings: {path: string; type: 'bearer' | 'header'; headerName?: string}[];
}

// Validate imported templates against the same JSON schema as the management endpoint.
let configurationValidator: z.ZodType | undefined;
export function isMcpWorkspaceConfiguration(value: unknown): value is McpWorkspaceConfiguration {
  // JSON modules widen nested literal types (e.g. "object") to string at compile time.
  configurationValidator ??= z.fromJSONSchema(configurationSchema as unknown as z.core.JSONSchema.JSONSchema);
  return configurationValidator.safeParse(value).success;
}

export interface McpWorkspaceVersion { version: string; configuration: McpWorkspaceConfiguration; catalog: McpToolCatalog; publication: NonNullable<McpWorkspaceDetail['publication']>; readOnly: true }
/** GET /:id/versions and GET /:id/versions/:version contain only real published snapshots. */
export interface McpWorkspaceVersions { items: NonNullable<McpWorkspaceDetail['publication']>[] }
