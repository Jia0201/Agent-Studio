import { z } from 'zod';

const hash = z.string().regex(/^[a-f0-9]{64}$/);
const uuid = z.uuid();
export const sandboxPathSchema = z.string().min(1).max(240).refine(value =>
  !['\\', String.fromCharCode(0), '\r', '\n'].some(char => value.includes(char)) && value.split('/').every(part => Boolean(part) && !part.startsWith('.') && !part.includes(':')),
'必须是无隐藏目录、无路径穿越的包内相对路径');
export const sandboxFileSchema = z.object({ path: sandboxPathSchema, sha256: hash, contentBase64: z.string().max(1_400_000) }).strict();
const sandboxNetworkBase = z.object({
  versionId: uuid, mode: z.enum(['deny', 'approved_https']).default('deny'),
  allowedHosts: z.array(z.string().max(253).regex(/^(?:[a-z0-9](?:[a-z0-9-]*[a-z0-9])?\.)+[a-z]{2,63}$/)).max(32).default([]),
  maxRequests: z.number().int().min(0).max(32).default(8), maxResponseBytes: z.number().int().min(1).max(1_048_576).default(262_144),
}).strict();
const uniqueHosts = (value: { allowedHosts: string[] }) => new Set(value.allowedHosts).size === value.allowedHosts.length;
export const sandboxNetworkSchema = sandboxNetworkBase.refine(uniqueHosts, '域名不得重复');
export const sandboxPolicyInputSchema = z.object({
  idempotencyKey: uuid, name: z.string().min(1).max(120),
  image: z.string().max(300).regex(/^[a-zA-Z0-9./:_-]+@sha256:[a-f0-9]{64}$/),
  network: sandboxNetworkBase.omit({ versionId: true }).refine(uniqueHosts, '域名不得重复'),
  timeoutSeconds: z.number().int().min(1).max(300).default(60),
  maxOutputBytes: z.number().int().min(1024).max(1_048_576).default(262_144),
}).strict();
export const sandboxSkillManifestSchema = z.object({
  name: z.string().regex(/^[a-zA-Z][a-zA-Z0-9_-]{0,79}$/), description: z.string().max(500), instructions: z.string().min(1).max(50_000),
  executionMode: z.literal('sandbox'), scriptsDeclared: z.literal(true), policyVersionId: uuid,
  packageHash: hash, entrypoint: sandboxPathSchema.refine(value => value.endsWith('.py')),
}).strict();
export const createSandboxPackageSchema = z.object({
  idempotencyKey: uuid, name: z.string().regex(/^[a-zA-Z][a-zA-Z0-9_-]{0,79}$/),
  description: z.string().max(500), instructions: z.string().min(1).max(50_000),
  policyVersionId: uuid, entrypoint: sandboxPathSchema.refine(value => value.endsWith('.py')),
  files: z.array(sandboxFileSchema).min(1).max(128), packageHash: hash,
}).strict();
export const sandboxInvokeSchema = z.object({
  memberKey: z.string().min(1).max(80), operationId: uuid,
  input: z.record(z.string(), z.unknown()).default({}),
}).strict();
export const sandboxExecutionSpecSchema = z.object({
  schemaVersion: z.literal('skill-sandbox/0.1.0'), executionId: uuid, operationId: uuid,
  tenantId: uuid, workspaceId: uuid, ownerUserId: uuid, runId: uuid,
  resourceVersionId: uuid, environmentVersionId: uuid, leaseEpoch: z.number().int().positive().max(Number.MAX_SAFE_INTEGER),
  memberKey: z.string().min(1).max(80), packageHash: hash,
  image: sandboxPolicyInputSchema.shape.image, entrypoint: sandboxPathSchema,
  files: z.array(sandboxFileSchema).min(1).max(128), input: z.record(z.string(), z.unknown()),
  timeoutSeconds: z.number().int().min(1).max(300), maxOutputBytes: z.number().int().min(1024).max(1_048_576), network: sandboxNetworkSchema,
}).strict();
export const sandboxEventSchema = z.object({
  leaseEpoch: z.number().int().positive(), operationId: uuid, sourceEventId: uuid,
  sequence: z.number().int().min(1).max(1000),
  event: z.object({ type: z.enum(['script.started', 'script.completed', 'egress.started', 'egress.completed', 'artifact.saved']),
    policyVersionId: uuid.optional(), host: z.string().max(253).optional(), method: z.enum(['GET', 'HEAD']).optional(),
    ordinal: z.number().int().nonnegative().max(32).optional(), status: z.union([z.number().int(), z.enum(['succeeded', 'failed'])]).optional(),
    bytes: z.number().int().nonnegative().optional(), exitCode: z.number().int().nullable().optional(),
    assetId: uuid.optional(), outputKey: sandboxPathSchema.optional(),
    runtime: z.literal('runsc').optional(), network: z.literal('none').optional(),
    resourceVersionId: uuid.optional(), packageHash: hash.optional(), environmentVersionId: uuid.optional(),
  }).strict(),
}).strict();
export const sandboxFinishSchema = z.object({
  leaseEpoch: z.number().int().positive(), status: z.enum(['succeeded', 'failed', 'timed_out', 'unknown']),
  exitCode: z.number().int().nullable().optional(), stdout: z.string().max(1_048_576).default(''), stderr: z.string().max(1_048_576).default(''),
  errorCode: z.string().regex(/^[A-Z0-9_]{1,80}$/).optional(),
}).strict().refine(value => value.status !== 'succeeded' || value.exitCode === 0, '成功必须来自退出码 0');
export const sandboxArtifactSchema = z.object({
  leaseEpoch: z.number().int().positive(), outputKey: sandboxPathSchema,
  contentBase64: z.string().max(1_400_000), sha256: hash,
}).strict();
export type SandboxFile = z.infer<typeof sandboxFileSchema>;
export type SandboxPolicyInput = z.infer<typeof sandboxPolicyInputSchema>;
export type SandboxPackageInput = z.infer<typeof createSandboxPackageSchema>;
export type SandboxInvoke = z.infer<typeof sandboxInvokeSchema>;
export type SandboxSpec = z.infer<typeof sandboxExecutionSpecSchema>;
export type SandboxEvent = z.infer<typeof sandboxEventSchema>;
export type SandboxFinish = z.infer<typeof sandboxFinishSchema>;
export type SandboxArtifact = z.infer<typeof sandboxArtifactSchema>;

// A deployment default is not evidence of this session's effective policy.
export type SessionIsolationMode = 'execution' | 'required' | 'off';
export function controlledSessionMode(mode: unknown): mode is 'execution' | 'required' {
  return mode === 'execution' || mode === 'required';
}

export function gatewaySessionMatches(mode: SessionIsolationMode, id: string): boolean {
  return mode === 'execution' ? /^exec_[0-9a-f]{32}$/.test(id)
    : mode === 'required' && /^sbx_[0-9a-f]{32}$/.test(id);
}

// The per-turn file contract is independent of the script package and its paths.
export type SessionFileAccess = {enabled: boolean; scriptFiles: boolean};
const sessionAttachmentSchema = z.object({
  name: z.string().min(1).max(256),
  contentBase64: z.string().max(1_398_104).refine(value => {
    try { return btoa(atob(value)) === value; } catch { return false; }
  }),
}).strict();
export const sessionFileInputShape = {
  fileAccess: z.literal(true).optional(),
  attachments: z.array(sessionAttachmentSchema).max(8).refine(items => {
    try {
      checkSessionSelection(items.map(({name, contentBase64}) => ({name, size: atob(contentBase64).length})), true);
      return true;
    } catch { return false; }
  }).optional(),
};
export type SessionAttachment = z.infer<typeof sessionAttachmentSchema>;
export type SessionFileInput = {fileAccess?: true; attachments?: SessionAttachment[]};
export type SessionFile = {id: string; name: string; size: number; sha256: string};
export type SessionFileResult = {attachments?: SessionFile[]; generatedFiles?: SessionFile[]};

const textTypes = ['txt','md','csv','tsv','json','jsonl','xml','yaml','yml','log'];
const directTypes = textTypes.concat(['pdf','png','jpg','jpeg','gif','webp']);
const scriptTypes = ['docx','xlsx','pptx','zip','bin'];
const fileId = /^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/;
const fileLimit = 1_048_576;
const extension = (name: string) => name.slice(name.lastIndexOf('.') + 1).toLowerCase();
export const sessionFileAccept = (scriptFiles: boolean) =>
  (scriptFiles ? directTypes.concat(scriptTypes) : directTypes).map(ext => '.' + ext).join(',');

function safeName(name: string) {
  return name.trim() === name && name.normalize('NFC') === name && Array.from(name).length <= 128 &&
    new TextEncoder().encode(name).length <= 240 && name.indexOf('.') > 0 && !name.endsWith('.') &&
    !/[/\\:\p{Cc}\p{Cs}\p{Bidi_Control}]/u.test(name);
}

export function checkSessionSelection(files: Pick<File, 'name'|'size'>[], scriptFiles: boolean) {
  if (files.length > 8) throw new Error('每轮最多选择 8 个文件。');
  const names = new Set<string>();
  let total = 0;
  for (const {name, size} of files) {
    if (!safeName(name)) throw new Error('请使用简短的文件名，去掉路径、隐藏字符和首尾空格。');
    const ext = extension(name);
    if (!directTypes.includes(ext)) {
      if (!scriptTypes.includes(ext)) throw new Error('暂不支持此文件类型。');
      if (!scriptFiles) throw new Error('Office、ZIP 和 BIN 需要已授权的文件工具。当前可上传文本、图片和 PDF。');
    }
    const key = name.toUpperCase().toLowerCase();
    if (names.has(key)) throw new Error('文件名重复，请先重命名。文件名不区分大小写。');
    names.add(key);
    if (!Number.isSafeInteger(size) || size < 0 || size > fileLimit) throw new Error('单个文件不能超过 1 MiB。');
    total += size;
  }
  if (total > 2 * fileLimit) throw new Error('本轮文件总大小不能超过 2 MiB。');
}

export async function sessionFileInput(files: File[], access?: SessionFileAccess): Promise<SessionFileInput> {
  if (access?.enabled !== true) {
    if (files.length) throw new Error('当前会话不支持附件。');
    return {};
  }
  if (!files.length) return {fileAccess: true};
  checkSessionSelection(files, access.scriptFiles === true);
  const attachments: SessionAttachment[] = [];
  for (const file of files) {
    const bytes = new Uint8Array(await file.arrayBuffer());
    if (bytes.length !== file.size) throw new Error('文件已变化，请重新选择。');
    if (textTypes.includes(extension(file.name))) {
      try { new TextDecoder('utf-8', {fatal: true}).decode(bytes); }
      catch { throw new Error('请将文本文件保存为 UTF-8 后重新选择。'); }
    }
    let raw = '';
    for (let i = 0; i < bytes.length; i += 16384) raw += String.fromCharCode(...bytes.subarray(i, i + 16384));
    attachments.push({name: file.name, contentBase64: btoa(raw)});
  }
  return {fileAccess: true, attachments};
}

// Only the server's file metadata can provide a download target. Never follow a supplied URL.
export function isSessionFileUrl(value: string) {
  try {
    const {pathname} = new URL(value, 'https://example.invalid/');
    return /\/agent-session-files(?:\/|$)/i.test(decodeURIComponent(pathname));
  } catch { return true; }
}

export function sessionFilePath(sessionId: string, runId: string, id: string) {
  if (typeof sessionId !== 'string' || (!fileId.test(sessionId) && !gatewaySessionMatches('execution', sessionId))
      || ![runId, id].every(value => typeof value === 'string' && fileId.test(value))) {
    throw new Error('文件标识无效，请重新读取会话。');
  }
  return '/agent-session-files/' + sessionId + '/' + runId + '/' + id;
}

export function sessionFiles(value: unknown): SessionFile[] {
  if (!Array.isArray(value) || !value.every(item => item && typeof item === 'object' &&
      Object.keys(item).length === 4 && typeof item.name === 'string' &&
      typeof item.id === 'string' && fileId.test(item.id) &&
      typeof item.sha256 === 'string' && /^[0-9a-f]{64}$/.test(item.sha256))) return [];
  try { checkSessionSelection(value, true); } catch { return []; }
  return new Set(value.map(item => item.id)).size === value.length ? value : [];
}

export async function verifiedSessionFile(response: Response, file: SessionFile): Promise<Blob> {
  if (!sessionFiles([file]).length || response.status !== 200 || response.redirected ||
      !/^attachment(?:;|$)/i.test(response.headers.get('Content-Disposition') ?? '')) {
    throw new Error('文件下载未获确认，请重新读取会话。');
  }
  const bytes = await response.arrayBuffer();
  if (bytes.byteLength !== file.size) throw new Error('下载内容不完整。');
  if (globalThis.crypto?.subtle) {
    const digest = new Uint8Array(await crypto.subtle.digest('SHA-256', bytes));
    if (Array.from(digest, b => b.toString(16).padStart(2, '0')).join('') !== file.sha256)
      throw new Error('下载文件与原记录不一致。');
  }
  return new Blob([bytes], {type: 'application/octet-stream'});
}
