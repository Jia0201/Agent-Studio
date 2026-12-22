import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import Ajv2020 from 'ajv/dist/2020.js';
import {
  A2UI_DEMO_PRESETS,
  A2UI_V1_BASIC_CATALOG_ID,
  DEFAULT_A2UI_WORKSPACE_SETTINGS,
  a2uiCardGuideSchema,
  a2uiThemeCssVars,
  a2uiWorkspaceSettingsSchema,
  formatA2uiUserAction,
  parseA2uiContent,
  parseA2uiMessages,
} from '../typescript/a2ui.ts';

test('parseA2uiContent splits mixed markdown prose and ```a2ui JSONL blocks', () => {
  const reply = [
    '已为你查询到订单详情：',
    '',
    '```a2ui',
    A2UI_DEMO_PRESETS[0].jsonl,
    '```',
    '',
    '如需进一步处理请直接点击卡片按钮。',
  ].join('\n');

  const parsed = parseA2uiContent(reply);
  assert.equal(parsed.hasA2ui, true);
  assert.equal(parsed.segments.length, 3);
  assert.equal(parsed.segments[0].kind, 'markdown');
  assert.match(parsed.segments[0].text, /已为你查询到订单详情/);
  assert.equal(parsed.segments[1].kind, 'a2ui');
  assert.equal(parsed.segments[1].messages.length, 3);
  assert.equal(parsed.segments[2].kind, 'markdown');
  assert.match(parsed.segments[2].text, /如需进一步处理/);
});

test('parseA2uiContent keeps ordinary ```json code blocks as plain markdown', () => {
  const reply = '示例响应：\n```json\n{"orderId":"ORD-1","status":"paid"}\n```';
  const parsed = parseA2uiContent(reply);
  assert.equal(parsed.hasA2ui, false);
  assert.equal(parsed.segments.length, 1);
  assert.equal(parsed.segments[0].kind, 'markdown');
});

test('parseA2uiContent normalizes shorthand catalogId and supports standalone JSONL', () => {
  const raw = [
    '{"createSurface":{"surfaceId":"s1","catalogId":"basic"}}',
    '{"updateComponents":{"surfaceId":"s1","components":[{"id":"root","component":"Text","text":"ok"}]}}',
  ].join('\n');
  const parsed = parseA2uiContent(raw);
  assert.equal(parsed.hasA2ui, true);
  assert.equal(parsed.segments.length, 1);
  assert.equal(parsed.segments[0].kind, 'a2ui');
  assert.equal(parsed.segments[0].messages[0].version, '1.0');
  assert.equal(
    parsed.segments[0].messages[0].createSurface.catalogId,
    A2UI_V1_BASIC_CATALOG_ID
  );
});

test('parseA2uiContent streams open ```a2ui fence progressively without crashing', () => {
  const streaming = [
    '正在构建订单卡片：',
    '```a2ui',
    '{"version":"1.0","createSurface":{"surfaceId":"live-1"}}',
    '{"version":"1.0","updateComponents":{"surfaceId":"live-1","components":[{"id":"root","component":"Text","text":"加载中"}]}}',
    '{"version":"1.0","updateDataModel":',
  ].join('\n');

  const parsed = parseA2uiContent(streaming);
  assert.equal(parsed.hasA2ui, true);
  assert.equal(parsed.segments.length, 2);
  assert.equal(parsed.segments[1].kind, 'a2ui');
  assert.equal(parsed.segments[1].pending, true);
  assert.equal(parsed.segments[1].messages.length, 2);
});

test('parseA2uiMessages blocks prototype pollution and unsafe URLs', () => {
  const unsafeProto = JSON.stringify({
    version: '1.0',
    updateDataModel: {
      surfaceId: 's1',
      path: '/constructor/prototype',
      value: { pwn: true },
    },
  });
  const unsafeUrl = JSON.stringify({
    version: '1.0',
    updateComponents: {
      surfaceId: 's1',
      components: [
        { id: 'root', component: 'Image', url: 'javascript:alert(1)' },
      ],
    },
  });

  assert.deepEqual(parseA2uiMessages(unsafeProto), []);
  assert.deepEqual(parseA2uiMessages(unsafeUrl), []);
});

test('formatA2uiUserAction builds readable agent follow-up with context', () => {
  assert.equal(
    formatA2uiUserAction({
      name: 'track_shipment',
      surfaceId: 'order-card',
      userMessage: '查询物流轨迹',
      context: { orderId: 'ORD-1' },
    }),
    '查询物流轨迹\n\n[A2UI Action: track_shipment] {"orderId":"ORD-1"}'
  );
  assert.equal(
    formatA2uiUserAction({
      name: 'refresh',
      surfaceId: 'order-card',
    }),
    '[A2UI Action: refresh]'
  );
});

test('agent-definition v1 schema accepts presentation.members.*.a2uiEnabled boolean', () => {
  const ajv = new Ajv2020({ strict: false });
  const schema = JSON.parse(
    readFileSync(new URL('../schemas/agent-definition.v1.schema.json', import.meta.url), 'utf8')
  );
  const validate = ajv.compile(schema);
  const validDoc = {
    schemaVersion: 'agent-definition/1',
    name: '订单助手',
    entryMemberKey: 'main',
    members: [
      {
        key: 'main',
        name: '订单助手',
        systemPrompt: '你是订单助手',
        model: null,
        parameters: {},
        skills: [],
        mcpBindings: [],
        allowTargets: [],
      },
    ],
    limits: { maxIterations: 8, timeoutMs: 120000 },
    presentation: {
      versionId: '11111111-1111-4111-8111-111111111111',
      kind: 'single',
      templateKey: 'single',
      goal: '查询订单',
      members: {
        main: {
          role: '订单客服',
          a2uiEnabled: true,
          a2uiCardIds: ['22222222-2222-4222-8222-222222222222'],
        },
      },
    },
  };
  assert.equal(validate(validDoc), true, JSON.stringify(validate.errors));
});

test('a2uiWorkspaceSettingsSchema enforces core components and hex primaryColor', () => {
  const ok = a2uiWorkspaceSettingsSchema.safeParse({
    primaryColor: '#059669',
    borderRadius: 'lg',
    density: 'compact',
    allowedComponents: ['Card', 'Column', 'Row', 'Text', 'Button'],
  });
  assert.equal(ok.success, true);
  assert.equal(a2uiThemeCssVars(ok.data)['--a2ui-color-primary'], '#059669');
  assert.equal(a2uiThemeCssVars(ok.data)['--a2ui-border-radius'], '16px');

  const missingCore = a2uiWorkspaceSettingsSchema.safeParse({
    ...DEFAULT_A2UI_WORKSPACE_SETTINGS,
    allowedComponents: ['Card', 'Row', 'Text'],
  });
  assert.equal(missingCore.success, false);

  const badColor = a2uiWorkspaceSettingsSchema.safeParse({
    ...DEFAULT_A2UI_WORKSPACE_SETTINGS,
    primaryColor: 'red',
  });
  assert.equal(badColor.success, false);
});

test('a2uiCardGuideSchema validates saved business card guides', () => {
  const preset = A2UI_DEMO_PRESETS[0];
  const parsed = a2uiCardGuideSchema.safeParse({
    name: preset.title,
    category: preset.category,
    description: preset.description,
    sampleData: preset.sampleData,
    a2uiJsonl: preset.jsonl,
  });
  assert.equal(parsed.success, true);
});

test('card designer accepts natural language alone and scoped design refinements', async () => {
  const { a2uiGenerateCardRequestSchema } = await import('../typescript/a2ui.ts');
  const fixtures = JSON.parse(readFileSync(new URL('../fixtures/a2ui-card-generation.json', import.meta.url)));
  const schema = JSON.parse(readFileSync(new URL('../schemas/a2ui-card-generation.v1.schema.json', import.meta.url)));
  const ajv = new Ajv2020({ strict: false });
  ajv.addFormat('uuid', /^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i);
  const validate = ajv.compile(schema);
  for (const [group, cases] of Object.entries(fixtures)) {
    for (const request of cases) {
      assert.equal(validate(request), group === 'valid');
      assert.equal(a2uiGenerateCardRequestSchema.safeParse(request).success, group === 'valid');
    }
  }
  assert.equal(a2uiGenerateCardRequestSchema.safeParse({
    ...fixtures.valid[0], sampleData: { note: '长'.repeat(12000) },
  }).success, false);
});

test('all new v1 demo IDs are identifiers and old references are repaired without touching business data', () => {
  for (const preset of A2UI_DEMO_PRESETS) {
    const { components } = JSON.parse(preset.jsonl.split('\n')[1]).updateComponents;
    for (const component of components) assert.match(component.id, /^[a-zA-Z_]\w*$/);
  }
  const [message] = parseA2uiMessages(JSON.stringify({
    version: '1.0', updateComponents: { surfaceId: 'test-card', components: [
      { id: 'root', component: 'Tabs', tabs: [{ title: 'x-y', child: 'x-y' }] },
      { id: 'x-y', component: 'Text', text: { '@path': '/x-y' } },
      { id: 'x_y', component: 'Text', text: 'x-y' },
    ] },
  }));
  const [tabs, text, sibling] = message.updateComponents.components;
  assert.equal(message.updateComponents.surfaceId, 'test-card');
  assert.notEqual(text.id, sibling.id);
  assert.match(text.id, /^[a-zA-Z_]\w*$/);
  assert.deepEqual(tabs.tabs, [{ title: 'x-y', child: text.id }]);
  assert.equal(text.text['@path'], '/x-y');
  assert.equal(sibling.text, 'x-y');
});

test('strict editing rejects a malformed or unsafe extra line without breaking streaming', () => {
  const good = A2UI_DEMO_PRESETS[0].jsonl;
  for (const bad of ['invalid', '{"other":true}', '{"updateDataModel":{"path":"/constructor"}}']) {
    assert.deepEqual(parseA2uiMessages(good+'\n'+bad, {strict: true}), []);
    assert.equal(parseA2uiMessages(good+'\n'+bad).length, 3);
  }
});

test('only valid card theme values override the workspace', () => {
  const vars = a2uiThemeCssVars(DEFAULT_A2UI_WORKSPACE_SETTINGS, { primaryColor:'#ffeedd', accentColor:'#123456' });
  assert.equal(vars['--a2ui-color-primary'], '#ffeedd');
  assert.equal(vars['--a2ui-color-accent'], '#123456');
  assert.notEqual(vars['--a2ui-color-on-primary'], '#ffffff');
  assert.equal(a2uiThemeCssVars({primaryColor:'#774411'}, { primaryColor:'url(bad)' })['--a2ui-color-primary'], '#774411');
});

test('Studio visual data validates progress, trend axes, dynamic color and legacy fallback', async () => {
  const { studioVisualSchema, seriesPoints, cardArtwork, bindCardVisual } = await import('../typescript/a2ui-visual.ts');
  const [order, approval, metrics] = A2UI_DEMO_PRESETS.map(preset =>
    JSON.parse(preset.jsonl.split('\n')[2]).updateDataModel.value.studioVisual);
  for (const data of [order, approval, metrics, {value: 0}]) assert.equal(studioVisualSchema.safeParse(data).success, true);
  for (const data of [
    { ...order, activeStep: 4 }, { ...metrics, captions: ['A', 'B'] },
    { series: [1] }, { series: [1, NaN] }, { series: Array(33).fill(1) },
    { value: 'x'.repeat(41) }, { html: '<script>' },
  ]) assert.equal(studioVisualSchema.safeParse(data).success, false);
  assert.equal(bindCardVisual({}, {}), undefined);
  assert.deepEqual(seriesPoints([0,0]), [{x: 0, y: 50}, {x: 100, y: 50}]);
  assert.deepEqual(seriesPoints([-1e308,1e308]), [{x: 0, y: 90}, {x: 100, y: 11}]);
  for (const kind of ['delivery', 'receipt', 'spotlight']) {
    const art = cardArtwork(kind, '#234567', '#345678');
    assert.match(art, /^url\("data:image\/svg\+xml,/);
    assert.notEqual(art, cardArtwork(kind, '#f56d34', '#ab9967'));
    assert.doesNotMatch(decodeURIComponent(cardArtwork(kind, 'badcolor', 'badcolor')), /badcolor|<script|<image/);
  }
});
