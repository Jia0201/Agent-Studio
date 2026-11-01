import { createHash } from 'node:crypto';
import { cp, mkdir, readFile, readdir, stat, writeFile } from 'node:fs/promises';
import { resolve, relative, join } from 'node:path';

// 仅复制明确指定的交接包，不读取环境变量文件或用户业务资产。
const source = resolve(process.argv[2] ?? '../../UI物料/Agent-Studio-Dev-Handoff-20260927');
const target = resolve('docs/agent-studio/handoff-20260927');
const expectedPrototype = 'f9918224d32b3afda0c3916136188e7eaa22e704abbae626bba2017290269749';
const digest = (data: Buffer) => createHash('sha256').update(data).digest('hex');
if (digest(await readFile(join(source, '03-UI/prototype.html'))) !== expectedPrototype) throw new Error('交接原型指纹不符，拒绝覆盖已确认的设计基准');
const exists = await stat(target).then(() => true, () => false);
if (exists) throw new Error('版本化副本已存在；请核对指纹，不原地覆盖');
await mkdir(target, { recursive: true });
const entries = await readdir(source);
for (const entry of entries) await cp(join(source, entry), join(target, entry), { recursive: true, force: false, errorOnExist: true });
const files: { path: string; sha256: string; bytes: number }[] = [];
async function collect(directory: string) {
  for (const entry of await readdir(directory, { withFileTypes: true })) {
    const path = join(directory, entry.name);
    if (entry.isSymbolicLink()) throw new Error('交接包不允许符号链接');
    if (entry.isDirectory()) await collect(path);
    else { const bytes = await readFile(path); files.push({ path: relative(target, path), sha256: digest(bytes), bytes: bytes.length }); }
  }
}
await collect(target);
await writeFile(join(target, 'PROVENANCE.json'), JSON.stringify({ version: '20260927', prototypeSha256: expectedPrototype, files }, null, 2) + '\n');
console.log(`已冻结 ${files.length} 个交接文件；不代表其中示例功能已经实现。`);
