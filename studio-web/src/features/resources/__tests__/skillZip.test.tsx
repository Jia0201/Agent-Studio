import {describe, expect, it} from 'vitest';
import {ZipReader, Uint8ArrayReader, Uint8ArrayWriter} from '@zip.js/zip.js/lib/zip-core-native.js';
import {bytesToBase64, fileBytes, textFile} from '../lib/skillFiles';
import {skillBatchZip, skillZip} from '../lib/skillZip';

const limits = {maxFiles:128, maxFileBytes:1048576, maxTotalBytes:2097152, maxImportBytes:3200000} as const;
const doc = {
  format: 'agent-studio-skill/1' as const, name: '报销', description: '测试', policyVersionId:'private',
  files: [textFile('SKILL.md', '# 报销\n'), textFile('scripts/main.py','pass'),
    {path:'附件/样本.bin', contentBase64:bytesToBase64(new Uint8Array([0, 255, 1, 204]))},
    textFile('examples/empty.txt','')],
};

describe('Skill ZIP export', () => {
  it('keeps each selected Skill in a separate re-importable ZIP with a safe unique name', async () => {
    const progress: number[] = [];
    const bytes = await skillBatchZip([{id:'1'}, {id:'2'}], limits, new AbortController().signal,
      async () => ({...doc, name:'../同名'}), value => progress.push(value));
    const reader = new ZipReader(new Uint8ArrayReader(bytes), {useWebWorkers:false});
    try {
      const entries = await reader.getEntries();
      expect(entries.map(entry => entry.filename)).toEqual(['01-.._同名.zip', '02-.._同名.zip']);
      for (const entry of entries) {
        if (entry.directory) throw new Error('Expected file');
        const inner = new ZipReader(new Uint8ArrayReader(await entry.getData(new Uint8ArrayWriter())), {useWebWorkers:false});
        expect((await inner.getEntries()).map(file => file.filename)).toEqual(doc.files.map(file => file.path));
        await inner.close();
      }
      expect(progress).toEqual([1,2]);
    } finally {
      await reader.close();
    }
  });
  it('round-trips root instructions, relative paths, empty files and binary contents without platform metadata', async () => {
    const bytes = await skillZip(doc, limits, new AbortController().signal);
    const reader = new ZipReader(new Uint8ArrayReader(bytes), {useWebWorkers:false});
    try {
      const entries = await reader.getEntries();
      expect(entries.map(item=>item.filename)).toEqual(doc.files.map(file=>file.path));
      for (const [index, entry] of entries.entries()) {
        if (entry.directory) throw new Error('Expected file');
        expect(await entry.getData(new Uint8ArrayWriter(), {checkSignature:true})).toEqual(fileBytes(doc.files[index]));
      }
    } finally {
      await reader.close();
    }
  });
  it.each(['../outside','invalid\u0000name','SKILL.md','scripts','scripts/main.py/child'])('rejects invalid or conflicting path %s',async path=>{
    await expect(skillZip({...doc,files:[...doc.files,textFile(path,'bad')]},limits,new AbortController().signal))
      .rejects.toThrow('路径');
  });
  it('cancels a stale export before producing a download', async () => {
    const controller = new AbortController();
    controller.abort();
    await expect(skillZip(doc,limits,controller.signal)).rejects.toMatchObject({name:'AbortError'});
  });
});
