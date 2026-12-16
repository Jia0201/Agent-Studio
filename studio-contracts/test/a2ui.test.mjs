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
