import type {SkillMaterial} from '@agent-studio/contracts/skill-workspace';

export const accept = '.txt,.md,.json,.csv,.py,.yaml,.yml,.docx,.xlsx,.pdf,.png,.jpg,.jpeg,.webp,.zip';
const limit = 10 * 1024 * 1024;

async function imageText(file: File) {
  const bitmap = await createImageBitmap(file);
  const canvas = document.createElement('canvas');
  try {
    if (bitmap.width * bitmap.height > 16_000_000 || Math.max(bitmap.width, bitmap.height) > 8192) {
      throw new Error('图片过大，请缩小后重试。');
    }
    const scale = Math.min(1, 2400 / Math.max(bitmap.width, bitmap.height));
    canvas.width = Math.round(bitmap.width * scale);
    canvas.height = Math.round(bitmap.height * scale);
    const ctx = canvas.getContext('2d');
    if (!ctx) throw new Error('当前浏览器不支持图片识别。');
    ctx.fillStyle = 'white';
    ctx.fillRect(0, 0, canvas.width, canvas.height);
    ctx.drawImage(bitmap, 0, 0, canvas.width, canvas.height);
  } finally { bitmap.close(); }
  return (await import('./ocr')).recognize(canvas);
}

async function extract(file: File): Promise<string> {
  if (!file.size || file.size > limit) throw new Error('请选择非空且不超过 10 MiB 的文件。');
  if (/\.(docx|xlsx|zip)$/i.test(file.name)) {
    return (await import('./archiveMaterials')).archiveText(file, extract);
  }
  if (/\.pdf$/i.test(file.name)) return (await import('./pdf')).pdfText(file);
  if (/\.(png|jpe?g|webp)$/i.test(file.name)) return imageText(file);
  if (!/\.(txt|md|json|csv|py|ya?ml)$/i.test(file.name)) {
    throw new Error('请使用 TXT、MD、JSON、CSV、PY、YAML、DOCX、XLSX、PDF、PNG、JPEG、WebP 或 ZIP。');
  }
  if (file.size > 64000) throw new Error('单份物料最多 16,000 字。');
  try {
    return new TextDecoder('utf-8', {fatal: true}).decode(await file.arrayBuffer());
  } catch { throw new Error('请将文本保存为 UTF-8 编码后重试。'); }
}

export function checkMaterials(items: SkillMaterial[]) {
  if (items.length > 6) throw new Error('每次对话最多添加 6 份物料。');
  if (items.some(m => !m.content.trim() || m.content.includes('\0'))) throw new Error('未识别到有效文字，请检查文件。');
  if (items.some(m => m.content.length > 16000)) throw new Error('单份物料最多 16,000 字，请拆分后添加。');
  if (items.reduce((sum, m) => sum + m.content.length, 0) > 24000) throw new Error('物料合计最多 24,000 字。');
}

export async function addMaterials(existing: SkillMaterial[], files: File[]) {
  const items = [...existing];
  if (items.length + files.length > 6) throw new Error('每次对话最多添加 6 份物料。');
  for (const file of files) {
    if (!file.name.trim() || file.name.length > 128 || /[\\/\x00-\x1f\x7f]/.test(file.name)) throw new Error('文件名不合法或超过 128 字。');
    if (items.some(item => item.name === file.name)) throw new Error('已有同名物料，请先移除或重命名。');
    try {
      items.push({name: file.name, content: (await extract(file)).trim()});
      checkMaterials(items);
    } catch (error) {
      const detail = error instanceof Error && /[\u4e00-\u9fff]/.test(error.message)
        ? error.message : '无法读取，请检查格式、加密状态或文件是否损坏。';
      throw new Error(file.name + ' · ' + detail);
    }
  }
  return items;
}
