import {readFileSync} from 'node:fs';
import {afterEach, expect, it, vi} from 'vitest';
import {readBuiltins} from '../builtinCatalog';

const {valid, invalid} = JSON.parse(readFileSync('../studio-contracts/fixtures/builtin-agent.json', 'utf8'));

afterEach(() => vi.unstubAllGlobals());

async function read(card: unknown) {
  vi.stubGlobal('fetch', vi.fn(async () => Response.json({agents: [card, valid[2]], activity: []})));
  const {agents} = await readBuiltins(new AbortController().signal);
  expect(agents[1].systemPrompt).toBe(valid[2].systemPrompt);
  return agents[0];
}

it('读取共享的助手契约，保留卡片技能与版本信息', async () => {
  const card = await read(valid[0]);
  expect(card.skills).toEqual(valid[0].skills);
  expect(card.skillStatus).toBeUndefined();
});

it('内置技能不可用或返回不完整时只隔离受影响的助手', async () => {
  for (const sample of [valid[1], ...invalid, {...valid[0], skills: [null]}]) {
    const card = await read(sample);
    expect(card).toMatchObject({id: 'a2ui-builder', skillStatus: 'unavailable', tools: [], systemPrompt: ''});
    expect(card.skills).toBeUndefined();
  }
});
