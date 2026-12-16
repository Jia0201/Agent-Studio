import { ZipReader, Uint8ArrayReader, Uint8ArrayWriter, type FileEntry } from '@zip.js/zip.js/lib/zip-core-native.js';
import { validFilePath } from '../lib/skillFiles';
import { accept } from './materials';

type Entries = Map<string, FileEntry>;
type Extract = (file: File) => Promise<string>;
type Budget = { bytes: number; entries: number };
const MiB = 1024 * 1024;
const types = new Set(accept.split(','));
// A DOCX/XLSX passed back through extract() shares the enclosing ZIP's limits.
const budgets = new WeakMap<File, Budget>();

async function checkedEntries(reader: ZipReader<Uint8Array>, budget: Budget, bundle: boolean) {
  const entries: Entries = new Map();
  const seen = new Set<string>();
  for await (const entry of reader.getEntriesGenerator()) {
    if (++budget.entries > 512) throw new Error('压缩文件的内部条目超过 512 个。');
    if (entry.encrypted) throw new Error('暂不支持加密的压缩文件或文档。');
    const mode = entry.externalFileAttributes >>> 28;
    if (mode && mode !== (entry.directory ? 4 : 8)) throw new Error('压缩文件不能包含链接或特殊文件。');
    const name = entry.directory ? entry.filename.replace(/\/$/, '') : entry.filename;
    // Standard Office packages contain the relationship part "_rels/.rels".
    const key = name.normalize('NFKC').toLowerCase();
    if ((!validFilePath(key) && (bundle || key !== '_rels/.rels')) ||
        /[\x00-\x1f\x7f\u202a-\u202e\u2066-\u2069]/.test(key) ||
        (bundle && (entry.msdosAttributes?.hidden || key.split('/').includes('__macosx'))) ||
        seen.has(key)) throw new Error('压缩文件含有不安全、隐藏或重复的路径。');
    seen.add(key);
    const size = entry.uncompressedSize;
    if (!Number.isSafeInteger(size) || size < 0 || budget.bytes + size > 24 * MiB) {
      throw new Error('解压后的内容合计不能超过 24 MiB。');
    }
    budget.bytes += size;
    if (entry.directory) continue;
    if (bundle) {
      if (entries.size >= 12) throw new Error('每个 ZIP 最多包含 12 份物料。');
      if (size > 10 * MiB || !size) throw new Error('解压后每个文件须非空且不超过 10 MiB。');
      const ext = name.slice(name.lastIndexOf('.')).toLowerCase();
      if (ext === '.zip') throw new Error('不支持嵌套 ZIP 压缩包。');
      if (!types.has(ext)) throw new Error('ZIP 中有不支持的文件格式，请移除 ' + name + '。');
    }
    entries.set(name, entry);
  }
  return entries;
}

async function xmlPart(entries: Entries, path: string, root: string) {
  const entry = entries.get(path);
  if (!entry) throw new Error('文档缺少必要的 XML 文件。');
  if (entry.uncompressedSize > 3 * MiB) throw new Error('文档中的单个 XML 文件超过 3 MiB，请拆分文档。');
  const bytes = await entry.getData(new Uint8ArrayWriter());
  const xml = new TextDecoder('utf-8', { fatal: true }).decode(bytes);
  if (/<!\s*(?:DOCTYPE|ENTITY)\b/i.test(xml) || xml.includes('\0')) {
    throw new Error('文档含有不支持的 XML 声明。');
  }
  if (xml.split('<', 100_001).length > 100_000) throw new Error('文档 XML 结构过于复杂，请拆分后重试。');
  const doc = new DOMParser().parseFromString(xml, 'application/xml');
  if (doc.documentElement.localName !== root || doc.getElementsByTagNameNS('*', 'parsererror').length) {
    throw new Error('文档 XML 格式有误。');
  }
  return doc.documentElement;
}

function wordText(node: Element, depth = 0): string {
  if (depth > 96) throw new Error('Word 文档的 XML 层级过多。');
  switch (node.localName) {
    case 't': return node.textContent ?? '';
    case 'br': case 'cr': return '\n';
    case 'tab': return '\t';
    case 'del': return '';
  }
  const children = Array.from(node.children);
  if (node.localName === 'tr') {
    return children.filter(child => child.localName === 'tc')
      .map(cell => wordText(cell, depth + 1).trim()).join('\t') + '\n';
  }
  const text = children.map(child => wordText(child, depth + 1)).join('');
  return node.localName === 'p' ? text + '\n' : text;
}

const descendants = (node: Element, name: string) => Array.from(node.getElementsByTagNameNS('*', name));
function richText(node: Element) {
  return descendants(node, 't').map(part => {
    if (part.childElementCount) throw new Error('Excel 文本结构无效。');
    return part.textContent;
  }).join('');
}

async function worksheets(entries: Entries) {
  const isSheet = (path: string) => /^xl\/worksheets\/[^/]+\.xml$/.test(path);
  if (!entries.has('xl/workbook.xml') || !entries.has('xl/_rels/workbook.xml.rels')) {
    return [...entries.keys()].filter(isSheet).map(path => ({ path, name: path.split('/').at(-1)!.slice(0, -4) }));
  }
  const workbook = await xmlPart(entries, 'xl/workbook.xml', 'workbook');
  const rels = await xmlPart(entries, 'xl/_rels/workbook.xml.rels', 'Relationships');
  const paths = new Map<string, string>();
  for (const rel of descendants(rels, 'Relationship')) {
    const target = rel.getAttribute('Target') ?? '';
    const path = target.startsWith('/') ? target.slice(1) : 'xl/' + target;
    if (rel.getAttribute('TargetMode') !== 'External' && isSheet(path)) {
      paths.set(rel.getAttribute('Id') ?? '', path);
    }
  }
  const used = new Set<string>();
  return descendants(workbook, 'sheet').map(sheet => {
    const id = Array.from(sheet.attributes).find(attr => attr.localName === 'id')?.value;
    const path = id && paths.get(id);
    if (!path || used.has(path)) throw new Error('Excel 工作表引用缺失、重复或不受支持。');
    used.add(path);
    return { path, name: sheet.getAttribute('name') || path };
  });
}

function cellValue(cell: Element, shared: string[]) {
  const type = cell.getAttribute('t');
  if (type === 'inlineStr') return richText(cell);
  // Only use the cached value. Never evaluate a formula or resolve external data.
  const value = descendants(cell, 'v')[0]?.textContent ?? '';
  if (type !== 's') return value;
  if (!/^\d+$/.test(value) || shared[Number(value)] === undefined) throw new Error('Excel 文本索引无效。');
  return shared[Number(value)];
}

function bounded(value: string) {
  if (value.length > 16_000) throw new Error('单份物料最多 16,000 字，请拆分后添加。');
  return value;
}

async function excelText(entries: Entries) {
  const strings = 'xl/sharedStrings.xml';
  const shared = entries.has(strings) ? Array.from((await xmlPart(entries, strings, 'sst')).children)
    .filter(node => node.localName === 'si').map(richText) : [];
  let result = '';
  for (const { path, name } of await worksheets(entries)) {
    const sheet = await xmlPart(entries, path, 'worksheet');
    let text = '';
    for (const row of descendants(sheet, 'row')) {
      let column = 0;
      for (const cell of Array.from(row.children).filter(child => child.localName === 'c')) {
        const letters = cell.getAttribute('r')?.match(/^[A-Z]+/)?.[0];
        const next = letters ? [...letters].reduce((n, letter) => n * 26 + letter.charCodeAt(0) - 64, 0) : column + 1;
        if (next <= column || next > 16384) throw new Error('Excel 列编号无效。');
        const separator = '\t'.repeat(next - column - (column === 0 ? 1 : 0));
        text = bounded(text + separator + cellValue(cell, shared));
        column = next;
      }
      if (column) text = bounded(text + '\n');
    }
    if (text.trim()) result = bounded(result + '【' + name + '】\n' + text);
  }
  return result;
}

async function bundleText(entries: Entries, extract: Extract, budget: Budget) {
  let result = '';
  for (const [path, entry] of entries) {
    const bytes = await entry.getData(new Uint8ArrayWriter());
    if (bytes[0] === 80 && bytes[1] === 75 && !/\.(docx|xlsx)$/i.test(path) &&
        ((bytes[2] === 3 && bytes[3] === 4) || (bytes[2] === 5 && bytes[3] === 6))) {
      throw new Error('不支持嵌套 ZIP 压缩包。');
    }
    const file = new File([bytes], path.split('/').at(-1)!);
    budgets.set(file, budget);
    const content = (await extract(file)).trim();
    if (!content || content.includes('\0')) throw new Error('ZIP 中未能提取有效文字，请检查 ' + path + '。');
    result = bounded(result + (result ? '\n\n' : '') + '【' + path + '】\n' + content);
  }
  return result;
}

export async function archiveText(file: File, extract: Extract): Promise<string> {
  if (!file.size || file.size > 10 * MiB) throw new Error('请选择非空且不超过 10 MiB 的文件。');
  const ext = file.name.split('.').at(-1)?.toLowerCase();
  const budget = budgets.get(file) ?? { bytes: 0, entries: 0 };
  const reader = new ZipReader(new Uint8ArrayReader(new Uint8Array(await file.arrayBuffer())), {
    checkSignature: true, checkOverlappingEntry: true, useWebWorkers: false,
  });
  try {
    const entries = await checkedEntries(reader, budget, ext === 'zip');
    let text: string;
    if (ext === 'docx') text = wordText(await xmlPart(entries, 'word/document.xml', 'document'));
    else if (ext === 'xlsx') text = await excelText(entries);
    else if (ext === 'zip') text = await bundleText(entries, extract, budget);
    else throw new Error('不支持此压缩文件格式。');
    if (!text.trim()) throw new Error('未能从文档或压缩包中提取文字。');
    return bounded(text.trim());
  } catch (error) {
    if (error instanceof Error && /[\u4e00-\u9fff]/.test(error.message)) throw error;
    throw new Error('压缩文件或文档损坏、已加密或格式不受支持。');
  } finally {
    await reader.close();
  }
}
