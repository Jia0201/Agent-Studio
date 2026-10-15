import { createHmac } from 'node:crypto';
import { createSandboxPackageSchema, sandboxFileSchema, type SandboxFile, type SandboxPackageInput, type SandboxFinish } from '../contracts/agent/sandbox';
import { AppError, equal, sha256 } from './security';

export const sandboxError = (status: number, code: string, message: string) => new AppError(status, message, code);
/** 与 Python broker 一致的文件清单摘要；不接受未规范化 base64 或隐式路径。 */
export function decodeSandboxFile(file: SandboxFile): Buffer {
  sandboxFileSchema.parse(file);
  const bytes = Buffer.from(file.contentBase64, 'base64');
  if (bytes.toString('base64') !== file.contentBase64 || bytes.length > 1_048_576 || sha256(bytes) !== file.sha256)
    throw sandboxError(400, 'SKILL_FILE_INVALID', '包文件编码、大小或摘要不符');
  return bytes;
}
export function sandboxPackageHash(files: Pick<SandboxFile, 'path' | 'sha256'>[]): string {
  return sha256(JSON.stringify([...files].sort((a, b) => a.path < b.path ? -1 : a.path > b.path ? 1 : 0).map(({ path, sha256: digest }) => ({ path, sha256: digest }))));
}
export function validateSandboxPackage(raw: SandboxPackageInput) {
  const input = createSandboxPackageSchema.parse(raw), paths = new Set<string>(); let total = 0;
  const manifest = input.files.map(file => {
    if (paths.has(file.path)) throw sandboxError(400, 'SKILL_PATH_DUPLICATE', '包文件路径重复');
    paths.add(file.path); const bytes = decodeSandboxFile(file); total += bytes.length;
    return { path: file.path, sha256: file.sha256, bytes: bytes.length };
  });
  if (total > 2_097_152 || !paths.has(input.entrypoint) || !paths.has('SKILL.md') || sandboxPackageHash(input.files) !== input.packageHash)
    throw sandboxError(400, 'SKILL_PACKAGE_INVALID', '完整包必须包含 SKILL.md、入口脚本，且总大小和摘要匹配');
  for (const path of paths) {
    const parts = path.split('/');
    for (let index = 1; index < parts.length; index++) if (paths.has(parts.slice(0, index).join('/')))
      throw sandboxError(400, 'SKILL_PATH_CONFLICT', '同一路径不能同时是文件和目录');
  }
  return { input, manifest };
}
export function sandboxGrant(key: string, execution: { id: string; runEpoch: number; requestHash: string; grantExpiresAt: Date }) {
  if (key.length < 32) throw sandboxError(503, 'SANDBOX_GRANT_UNAVAILABLE', '沙箱授权未配置');
  return createHmac('sha256', key).update(JSON.stringify(['skill-sandbox-grant/0.1.0', execution.id, execution.runEpoch, execution.requestHash, execution.grantExpiresAt.toISOString()])).digest('hex');
}
export function assertSandboxGrant(key: string, token: string, execution: Parameters<typeof sandboxGrant>[1], now = new Date()) {
  if (execution.grantExpiresAt <= now || !/^[a-f0-9]{64}$/.test(token) || !equal(token, sandboxGrant(key, execution)))
    throw sandboxError(401, 'SANDBOX_GRANT_INVALID', '沙箱执行授权无效或已到期');
}
export function assertSandboxEpoch(expected: number, received: number) {
  if (expected !== received) throw sandboxError(409, 'STALE_LEASE', '旧执行实例不能写回结果');
}
type PrivateScope = { workspaceId: string; ownerUserId: string; tenantId: string };
/** workspace 后续重新归属也不能让旧租户资产静默成为新租户资产。 */
export function assertSandboxPrivateScope(current: PrivateScope, parent: PrivateScope | null | undefined, object?: { workspaceId: string; ownerUserId: string }) {
  if (!parent || parent.tenantId !== current.tenantId || parent.workspaceId !== current.workspaceId || parent.ownerUserId !== current.ownerUserId || (object && (object.workspaceId !== current.workspaceId || object.ownerUserId !== current.ownerUserId)))
    throw sandboxError(404, 'SANDBOX_ASSET_NOT_FOUND', '执行或私有资产不存在');
}
export function assertSandboxFinish(status: string, previousHash: string | null, input: SandboxFinish, maxBytes: number) {
  if (Buffer.byteLength(input.stdout) + Buffer.byteLength(input.stderr) > maxBytes)
    throw sandboxError(413, 'SANDBOX_OUTPUT_TOO_LARGE', '脚本输出超过冻结限制');
  const digest = sha256(JSON.stringify(input));
  if (previousHash && previousHash !== digest) throw sandboxError(409, 'SANDBOX_FINISH_CONFLICT', '终态不能被另一份结果覆盖');
  if (!previousHash && status !== 'running') throw sandboxError(409, 'SANDBOX_NOT_RUNNING', '沙箱未执行或结果已未知');
  return digest;
}
