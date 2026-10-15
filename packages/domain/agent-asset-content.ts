import { inflateRawSync } from 'node:zlib';
import type { AgentAssetPurpose } from './agent-assets';

export type ValidatedAgentContent = {
  entryCount: number;
  uncompressedBytes: number;
};

export class AgentContentError extends Error {
  readonly statusCode = 400;
  readonly code = 'INVALID_AGENT_ASSET_CONTENT';
  constructor(message: string) {
    super(message);
    this.name = 'AgentContentError';
  }
}

const utf8 = new TextDecoder('utf-8', { fatal: true });
const text = (bytes: Buffer) => {
  try { return utf8.decode(bytes); }
  catch { throw new AgentContentError('内容不是有效 UTF-8'); }
};
const rejectNul = (value: string) => {
  if (value.includes('\0')) throw new AgentContentError('文本内容包含 NUL 字节');
};

function validateJson(bytes: Buffer, checkpoint = false): ValidatedAgentContent {
  const source = text(bytes); rejectNul(source);
  let value: unknown;
  try { value = JSON.parse(source); }
  catch { throw new AgentContentError('JSON 内容无法解析'); }
  if (value === null || typeof value !== 'object') throw new AgentContentError('JSON 顶层必须为对象或数组');
  if (checkpoint) {
    const record = value as Record<string, unknown>;
    if (typeof record.schemaVersion !== 'string' || !['safe_boundary', 'diagnostic_only'].includes(String(record.resumability))) {
      throw new AgentContentError('检查点缺少 schemaVersion 或受控 resumability');
    }
  }
  return { entryCount: 1, uncompressedBytes: bytes.length };
}

function validateJsonLines(bytes: Buffer): ValidatedAgentContent {
  const source = text(bytes); rejectNul(source);
  const lines = source.split(/\r?\n/).filter(line => line.trim().length > 0);
  if (lines.length === 0) throw new AgentContentError('JSONL 至少需要一条记录');
  if (lines.length > 100_000) throw new AgentContentError('JSONL 记录数量超限');
  for (const line of lines) {
    if (Buffer.byteLength(line, 'utf8') > 1024 * 1024) throw new AgentContentError('JSONL 单行大小超限');
    try {
      const value: unknown = JSON.parse(line);
      if (value === null || typeof value !== 'object') throw new Error('not-object');
    } catch { throw new AgentContentError('JSONL 包含无效记录'); }
  }
  return { entryCount: lines.length, uncompressedBytes: bytes.length };
}

type ZipEntry = { name: string; compressedSize: number; uncompressedSize: number; method: number; flags: number; externalAttributes: number; localOffset: number };
const u16 = (bytes: Buffer, offset: number) => bytes.readUInt16LE(offset);
const u32 = (bytes: Buffer, offset: number) => bytes.readUInt32LE(offset);
const ZIP_LIMITS = { entries: 256, totalBytes: 64 * 1024 * 1024, entryBytes: 8 * 1024 * 1024, ratio: 200, skillMdBytes: 1024 * 1024 } as const;

function findEndOfCentralDirectory(bytes: Buffer) {
  const start = Math.max(0, bytes.length - 65_557);
  for (let offset = bytes.length - 22; offset >= start; offset--) if (u32(bytes, offset) === 0x06054b50) return offset;
  throw new AgentContentError('Skill ZIP 缺少中央目录');
}

function safeZipPath(name: string) {
  if (!name || name.includes('\0') || name.includes('\\') || name.startsWith('/') || /^[A-Za-z]:/.test(name)) throw new AgentContentError('Skill ZIP 包含非法路径');
  const parts = name.split('/');
  if (parts.some(part => part === '..' || part === '.')) throw new AgentContentError('Skill ZIP 包含路径穿越');
}

function readZipEntries(bytes: Buffer): ZipEntry[] {
  if (bytes.length < 22) throw new AgentContentError('Skill ZIP 内容不完整');
  const eocd = findEndOfCentralDirectory(bytes);
  const disk = u16(bytes, eocd + 4), centralDisk = u16(bytes, eocd + 6);
  const diskEntries = u16(bytes, eocd + 8), entries = u16(bytes, eocd + 10);
  const centralSize = u32(bytes, eocd + 12), centralOffset = u32(bytes, eocd + 16);
  if (disk !== 0 || centralDisk !== 0 || diskEntries !== entries) throw new AgentContentError('不支持分卷 Skill ZIP');
  if (entries === 0xffff || centralSize === 0xffffffff || centralOffset === 0xffffffff) throw new AgentContentError('不支持 ZIP64 Skill 包');
  if (entries === 0 || entries > ZIP_LIMITS.entries || centralOffset + centralSize > eocd) throw new AgentContentError('Skill ZIP 文件数量或中央目录无效');
  const result: ZipEntry[] = [], names = new Set<string>(); let offset = centralOffset, total = 0;
  for (let index = 0; index < entries; index++) {
    if (offset + 46 > bytes.length || u32(bytes, offset) !== 0x02014b50) throw new AgentContentError('Skill ZIP 中央目录损坏');
    const flags = u16(bytes, offset + 8), method = u16(bytes, offset + 10), compressedSize = u32(bytes, offset + 20), uncompressedSize = u32(bytes, offset + 24);
    const nameLength = u16(bytes, offset + 28), extraLength = u16(bytes, offset + 30), commentLength = u16(bytes, offset + 32);
    const externalAttributes = u32(bytes, offset + 38), localOffset = u32(bytes, offset + 42), end = offset + 46 + nameLength + extraLength + commentLength;
    if (end > bytes.length || nameLength === 0) throw new AgentContentError('Skill ZIP 条目损坏');
    const name = text(bytes.subarray(offset + 46, offset + 46 + nameLength)); safeZipPath(name);
    if (names.has(name)) throw new AgentContentError('Skill ZIP 包含重复路径'); names.add(name);
    const unixMode = externalAttributes >>> 16;
    if ((unixMode & 0o170000) === 0o120000) throw new AgentContentError('Skill ZIP 禁止软链接');
    if ((flags & 0x1) !== 0) throw new AgentContentError('Skill ZIP 禁止加密条目');
    if (![0, 8].includes(method)) throw new AgentContentError('Skill ZIP 使用了不支持的压缩算法');
    if (uncompressedSize > ZIP_LIMITS.entryBytes) throw new AgentContentError('Skill ZIP 单文件解压大小超限');
    if (uncompressedSize > 1024 * 1024 && (compressedSize === 0 || uncompressedSize / compressedSize > ZIP_LIMITS.ratio)) throw new AgentContentError('Skill ZIP 压缩比异常');
    total += uncompressedSize; if (total > ZIP_LIMITS.totalBytes) throw new AgentContentError('Skill ZIP 解压总量超限');
    result.push({ name, compressedSize, uncompressedSize, method, flags, externalAttributes, localOffset }); offset = end;
  }
  if (offset !== centralOffset + centralSize) throw new AgentContentError('Skill ZIP 中央目录长度不一致');
  return result;
}

function entryBytes(archive: Buffer, entry: ZipEntry): Buffer {
  const offset = entry.localOffset;
  if (offset + 30 > archive.length || u32(archive, offset) !== 0x04034b50) throw new AgentContentError('Skill ZIP 本地条目损坏');
  const flags = u16(archive, offset + 6), method = u16(archive, offset + 8), nameLength = u16(archive, offset + 26), extraLength = u16(archive, offset + 28);
  if ((flags & 0x1) !== 0 || method !== entry.method) throw new AgentContentError('Skill ZIP 本地条目与中央目录不一致');
  if (offset + 30 + nameLength + extraLength > archive.length || text(archive.subarray(offset + 30, offset + 30 + nameLength)) !== entry.name) throw new AgentContentError('Skill ZIP 本地路径与中央目录不一致');
  const dataStart = offset + 30 + nameLength + extraLength, dataEnd = dataStart + entry.compressedSize;
  if (dataEnd > archive.length) throw new AgentContentError('Skill ZIP 压缩数据不完整');
  const compressed = archive.subarray(dataStart, dataEnd);
  let output: Buffer;
  try { output = entry.method === 0 ? Buffer.from(compressed) : inflateRawSync(compressed, { maxOutputLength: ZIP_LIMITS.entryBytes + 1 }); }
  catch { throw new AgentContentError('Skill ZIP 条目无法安全解压'); }
  if (output.length !== entry.uncompressedSize) throw new AgentContentError('Skill ZIP 解压大小与目录不一致');
  return output;
}

function validateSkillZip(bytes: Buffer): ValidatedAgentContent {
  const entries = readZipEntries(bytes), files = entries.filter(entry => !entry.name.endsWith('/'));
  const rootSkill = files.find(entry => entry.name === 'SKILL.md');
  if (!rootSkill) throw new AgentContentError('Skill ZIP 根目录缺少 SKILL.md');
  if (rootSkill.uncompressedSize > ZIP_LIMITS.skillMdBytes) throw new AgentContentError('SKILL.md 大小超限');
  const skillText = text(entryBytes(bytes, rootSkill)); rejectNul(skillText);
  if (!skillText.trim()) throw new AgentContentError('SKILL.md 不能为空');
  for (const entry of files) entryBytes(bytes, entry);
  return { entryCount: files.length, uncompressedBytes: files.reduce((sum, entry) => sum + entry.uncompressedSize, 0) };
}

export function validateAgentAssetContent(purpose: AgentAssetPurpose, bytes: Buffer): ValidatedAgentContent {
  switch (purpose) {
    case 'runtime_output_json': return validateJson(bytes);
    case 'context_snapshot_jsonl': return validateJsonLines(bytes);
    case 'checkpoint_json': return validateJson(bytes, true);
    case 'skill_package_zip': return validateSkillZip(bytes);
    case 'report_markdown':
    case 'resource_text': {
      const source = text(bytes); rejectNul(source);
      return { entryCount: 1, uncompressedBytes: bytes.length };
    }
  }
}
