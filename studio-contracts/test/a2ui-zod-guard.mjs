// 从各自的前端项目运行，验证实际安装给 A2UI 和共享契约的两条依赖链。
import assert from 'node:assert/strict';
import { realpathSync } from 'node:fs';
import { createRequire } from 'node:module';
import { dirname, join } from 'node:path';
import { pathToFileURL } from 'node:url';
import test from 'node:test';

for (const consumer of ['@a2ui/react', '@a2ui/web_core', '@agent-studio/contracts']) {
  const fromConsumer = createRequire(realpathSync(join('node_modules', consumer, 'package.json')));
  const major = consumer === '@agent-studio/contracts' ? '4' : '3';
  assert.equal(fromConsumer('zod/package.json').version.split('.')[0], major, consumer);
  const root = dirname(fromConsumer.resolve('zod/package.json'));
  const esm = await import(pathToFileURL(join(root, 'index.js')).href);
  for (const [format, { z }] of [['ESM', esm], ['CJS', fromConsumer('zod')]]) {
    for (const mode of ['safeParse', 'safeParseAsync']) {
      test(`${consumer} ${format} ${mode} 拒绝超长集合时跳过元素解析`, async () => {
        let visits = 0;
        const item = z.string().transform(value => {
          visits++;
          return value;
        });
        for (const [schema, input] of [
          [z.array(item).max(1), ['a', 'b']],
          [z.array(item).length(1), ['a', 'b']],
          [z.set(item).max(1), new Set(['a', 'b'])],
        ]) {
          const result = await schema[mode](input);
          assert.equal(result.success, false);
          assert.equal(result.error.issues[0].code, 'too_big');
          assert.equal(visits, 0);
        }
        const exact = z.array(item).length(1);
        assert.equal((await exact[mode]([])).error.issues[0].code, 'too_small');
        assert.deepEqual((await exact[mode](['a'])).data, ['a']);
        assert.deepEqual((await z.set(item).max(1)[mode](new Set(['a']))).data, new Set(['a']));
        assert.equal(visits, 2);
      });
    }
  }
}
