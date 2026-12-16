// @vitest-environment jsdom
import { File as NodeFile } from 'node:buffer';
import { Uint8ArrayReader, Uint8ArrayWriter, ZipWriter } from '@zip.js/zip.js/lib/zip-core-native.js';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { archiveText } from '../archiveMaterials';
import { addMaterials } from '../materials';

beforeEach(() => { vi.stubGlobal('File', NodeFile); });
afterEach(() => { vi.unstubAllGlobals(); });

async function pack(name: string, parts: Record<string, string | Uint8Array>, options = {}) {
  const zip = new ZipWriter(new Uint8ArrayWriter(), { useWebWorkers: false });
  for (const [path, content] of Object.entries(parts)) {
    const bytes = typeof content === 'string' ? new TextEncoder().encode(content) : content;
    await zip.add(path, new Uint8ArrayReader(bytes), options);
  }
  return new File([await zip.close()], name);
}

const word = '<w:document xmlns:w="urn:word"><w:body>' +
  '<w:p><w:r><w:t>订单</w:t></w:r><w:r><w:t>规则</w:t></w:r></w:p>' +
  '<w:tbl><w:tr><w:tc><w:p><w:r><w:t>状态</w:t></w:r></w:p></w:tc>' +
  '<w:tc><w:p><w:r><w:t>已完成</w:t></w:r></w:p></w:tc></w:tr></w:tbl>' +
  '</w:body></w:document>';
const extract = async (file: File): Promise<string> =>
  /\.(docx|xlsx)$/i.test(file.name) ? archiveText(file, extract) : file.text();

describe('archive materials', () => {
  it('combines Word paragraphs, runs and table cells without reading other package parts', async () => {
    const file = await pack('流程.docx', { '_rels/.rels': 'other', 'word/document.xml': word });
    expect(await archiveText(file, extract)).toBe('订单规则\n状态\t已完成');
  });

  it('reads multiple named worksheets, rich shared strings, inline strings and cached numbers', async () => {
    const file = await pack('规则.xlsx', {
      'xl/workbook.xml': '<workbook xmlns:r="urn:rel"><sheets><sheet name="规则" r:id="a"/><sheet name="结果" r:id="b"/></sheets></workbook>',
      'xl/_rels/workbook.xml.rels': '<Relationships><Relationship Id="a" Target="worksheets/sheet2.xml"/><Relationship Id="b" Target="/xl/worksheets/sheet1.xml"/></Relationships>',
      'xl/sharedStrings.xml': '<sst><si><r><t>数</t></r><r><t>量</t></r></si></sst>',
      'xl/worksheets/sheet1.xml': '<worksheet><sheetData><row><c t="inlineStr"><is><t>小计</t></is></c><c><f>SUM(A2)</f><v>6</v></c></row></sheetData></worksheet>',
      'xl/worksheets/sheet2.xml': '<worksheet><sheetData><row><c t="s" r="A1"><v>0</v></c><c r="C1"><v>3</v></c></row></sheetData></worksheet>',
    });
    const result = await archiveText(file, extract);
    expect(result).toMatch(/规则[\s\S]*数量\t\t3[\s\S]*结果[\s\S]*小计\t6/);
    expect(result).not.toContain('SUM');
  });

  it('extracts ZIP entries with their relative paths and accepts Office files inside', async () => {
    const doc = await pack('说明.docx', { 'word/document.xml': word });
    const file = await pack('物料.zip', {
      '资料/说明.docx': new Uint8Array(await doc.arrayBuffer()), '规范.md': '导出清单',
    });
    const [result] = await addMaterials([], [file]);
    expect(result.name).toBe('物料.zip');
    expect(result.content).toContain('资料/说明.docx');
    expect(result.content).toContain('订单规则');
    expect(result.content).toContain('规范.md');
    expect(result.content).toContain('导出清单');
  });

  it.each([
    ['../outside.txt', /路径/], ['.private/file.txt', /路径/], ['/file.txt', /路径/],
    ['nest.ZIP', /嵌套/], ['tool.exe', /不支持/],
  ])('rejects an invalid entry before passing anything to the extractor (%s)', async (path, message) => {
    const file = await pack('物料.zip', { 'good.txt': 'ok', [path]: 'content' });
    const read = vi.fn(extract);
    await expect(archiveText(file, read)).rejects.toThrow(message);
    expect(read).not.toHaveBeenCalled();
  });

  it('rejects encrypted files, links and malformed archives', async () => {
    const encrypted = await pack('file.zip', { 'readme.md': 'ok' }, { password: 'test', zipCrypto: true });
    await expect(archiveText(encrypted, extract)).rejects.toThrow(/加密/);
    const link = await pack('file.zip', { 'link.txt': 'readme.md' }, { unixMode: 0o120777 });
    await expect(archiveText(link, extract)).rejects.toThrow(/链接/);
    await expect(archiveText(new File(['bad'], 'bad.docx'), extract)).rejects.toThrow(/损坏/);
  });

  it('limits item count and total uncompressed bytes before reading materials', async () => {
    const files = Object.fromEntries(Array.from({ length: 13 }, (_, i) => [i + '.txt', 'a']));
    const read = vi.fn(extract);
    await expect(archiveText(await pack('file.zip', files), read)).rejects.toThrow(/12/);
    // Check the directory limits without allocating the declared archive size.
    const small = await pack('large.zip', { 'a.md': 'a', 'b.md': 'b', 'c.md': 'c' });
    const directory = new DataView(await small.arrayBuffer());
    for (let i = 0; i < directory.byteLength - 46; i++) {
      if (directory.getUint32(i, true) === 0x02014b50) directory.setUint32(i + 24, 9 * 1024 * 1024, true);
    }
    await expect(archiveText(new File([directory], small.name), read)).rejects.toThrow(/解压/);
    expect(read).not.toHaveBeenCalled();
  });

  it('limits text expansion when a shared value occurs in many cells', async () => {
    const file = await pack('表.xlsx', {
      'xl/sharedStrings.xml': '<sst><si><t>' + '内容'.repeat(500) + '</t></si></sst>',
      'xl/worksheets/sheet1.xml': '<worksheet><sheetData><row>' +
        '<c t="s"><v>0</v></c>'.repeat(20) + '</row></sheetData></worksheet>',
    });
    await expect(addMaterials([], [file])).rejects.toThrow(/16,000/);
  });

  it('rejects DTD and malformed XML without exposing the source', async () => {
    for (const xml of ['<!DOCTYPE document [<!ENTITY value "x">]>' + word, '<document>']) {
      const file = await pack('说明.docx', { 'word/document.xml': xml });
      await expect(archiveText(file, extract)).rejects.toThrow(/XML/);
    }
  });
});
