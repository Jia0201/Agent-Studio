import { downloadJson } from '../api/client';

export const maxBatchItems = 100;
const maxBytes = 32 * 1024 * 1024;
const byteSize = (text: string) => new TextEncoder().encode(text).byteLength;
const format = (kind: string) => 'agent-studio-' + kind + '-batch/1';

export async function parseBatch<Draft>(
  kind: string, files: File[], parseItem: (raw: unknown) => Draft,
): Promise<Draft[]> {
  if (!files.length || files.length > maxBatchItems || files.reduce((sum, file) => sum + file.size, 0) > maxBytes)
    throw new Error('一次最多选择 100 份配置，文件合计不超过 32 MB。');
  const drafts: Draft[] = [];
  for (const [index, file] of files.entries()) {
    let data: unknown;
    try {
      data = JSON.parse((await file.text()).replace(/^\uFEFF/, ''));
    } catch {
      throw new Error(`第 ${index + 1} 个文件不是有效的 JSON，请重新选择。`);
    }
    let rows: unknown[] = [data];
    if (data && typeof data === 'object' && 'format' in data && data.format === format(kind)) {
      if (!('items' in data) || !Array.isArray(data.items) || !data.items.length)
        throw new Error('导入包为空或格式错误。');
      rows = data.items;
    } else if (Array.isArray(data)) {
      rows = data;
    } else if (data && typeof data === 'object' && 'format' in data &&
        typeof data.format === 'string' && data.format.includes('-batch/')) {
      throw new Error('资源类型或导入包版本不匹配，请检查所选文件。');
    }
    if (!rows.length || rows.length + drafts.length > maxBatchItems)
      throw new Error('每次可导入 1 至 100 份配置，请分批选择。');
    for (const row of rows) drafts.push(parseItem(row));
  }
  return drafts;
}

// Only include each domain's portable configuration, never directory rows or ownership metadata.
export async function exportBatch<Item>(
  kind: string, items: Item[], exportItem: (item: Item, signal: AbortSignal) => Promise<unknown>,
  signal: AbortSignal, progress: (completed: number) => void,
) {
  const documents: unknown[] = [];
  let bytes = 0;
  for (const item of items) {
    signal.throwIfAborted();
    const document = await exportItem(item, signal);
    if (!document || typeof document !== 'object') throw new Error('未获取有效配置，请刷新后重试。');
    bytes += byteSize(JSON.stringify(document));
    if (bytes > maxBytes) throw new Error('文件超过 32 MB，请减少选中的数量。');
    documents.push(document);
    progress(documents.length);
  }
  signal.throwIfAborted();
  const packet = { format: format(kind), items: documents };
  if (byteSize(JSON.stringify(packet, null, 2)) > maxBytes)
    throw new Error('文件超过 32 MB，请减少选中的数量。');
  downloadJson(kind + '-batch.json', packet);
}
