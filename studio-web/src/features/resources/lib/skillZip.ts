import type {SkillDocument, SkillWorkspaceLimits} from '@agent-studio/contracts/skill-workspace';
import {fileBytes, filePathConflict, validFilePath} from './skillFiles';

type SkillExport = SkillDocument & {format: 'agent-studio-skill/1'};

export async function skillZip(doc: SkillExport, limits: SkillWorkspaceLimits, signal: AbortSignal) {
  if (doc?.format !== 'agent-studio-skill/1' || typeof doc.name !== 'string'
      || !Array.isArray(doc.files) || !doc.files.length || doc.files.length > limits.maxFiles)
    throw new Error('导出的 Skill 文件列表无效');
  const {ZipWriter, Uint8ArrayReader, Uint8ArrayWriter} = await import('@zip.js/zip.js/lib/zip-core-native.js');
  const zip = new ZipWriter(new Uint8ArrayWriter(), {
    useWebWorkers: false, dataDescriptor: false, zip64: false,
  });
  let total = 0;
  for (const [index, file] of doc.files.entries()) {
    signal.throwIfAborted();
    if (typeof file?.path !== 'string' || !validFilePath(file.path) || /[\x00-\x1f\x7f]/.test(file.path)
        || filePathConflict(file.path, doc.files.slice(0, index)) || typeof file.contentBase64 !== 'string')
      throw new Error('导出的 Skill 文件路径或内容无效');
    if (file.contentBase64.length > 4 * Math.ceil(limits.maxFileBytes / 3))
      throw new Error('导出的 Skill 单个文件超过大小限制');
    const bytes = fileBytes(file);
    total += bytes.byteLength;
    if (bytes.byteLength > limits.maxFileBytes || total > limits.maxTotalBytes)
      throw new Error('导出的 Skill 文件超过大小限制');
    await zip.add(file.path, new Uint8ArrayReader(bytes), {signal});
  }
  const bytes = await zip.close();
  if (bytes.byteLength > limits.maxImportBytes) throw new Error('ZIP 超过 Skill 导入限制');
  return bytes;
}

export async function downloadSkillZip(doc: SkillExport, limits: SkillWorkspaceLimits, signal: AbortSignal) {
  const data = await skillZip(doc, limits, signal);
  signal.throwIfAborted();
  const name = doc.name.replace(/[\\/:*?"<>|\x00-\x1f\x7f]/g, '_').trim() || 'skill';
  downloadZip(data, name);
}

// Each archive is independently importable, even if multiple Skills have the same name.
export async function skillBatchZip(
  items: {id:string}[], limits: SkillWorkspaceLimits, signal: AbortSignal,
  load: (id: string, signal: AbortSignal) => Promise<SkillExport>, progress: (count: number) => void,
) {
  const {ZipWriter, Uint8ArrayReader, Uint8ArrayWriter} = await import('@zip.js/zip.js/lib/zip-core-native.js');
  const zip = new ZipWriter(new Uint8ArrayWriter(), {useWebWorkers:false, level:0, zip64:false});
  let total = 0;
  for (const [index, item] of items.entries()) {
    signal.throwIfAborted();
    const doc = await load(item.id, signal);
    const data = await skillZip(doc, limits, signal);
    total += data.byteLength;
    if (total > 64 * 1024 * 1024) throw new Error('导出包超过 64 MB，请分批导出。');
    const name = doc.name.replace(/[\\/:*?"<>|\x00-\x1f\x7f]/g, '_').trim() || 'skill';
    await zip.add(String(index + 1).padStart(2, '0') + '-' + name + '.zip', new Uint8ArrayReader(data), {signal});
    progress(index + 1);
  }
  return zip.close();
}

export function downloadZip(data: Uint8Array<ArrayBuffer>, name: string) {
  const url = URL.createObjectURL(new Blob([data], {type: 'application/zip'}));
  try {
    const link = document.createElement('a');
    link.href = url;
    link.download = name + '.zip';
    link.click();
  } finally {
    setTimeout(() => URL.revokeObjectURL(url), 1000);
  }
}
