import { useState } from 'react';
import { ArrowDown, ArrowUp, Braces, Plus, Trash2 } from 'lucide-react';
import {
  A2UI_V1_BASIC_CATALOG_ID, parseA2uiMessages, type A2uiCardDesign, type A2uiEnvelope,
} from '@agent-studio/contracts/a2ui';
import { Button, Field, Input, Select } from '@/shared/ui';
import { cardDesign } from './cardDraft';

type FieldRow = { key: string; label: string; example: string };
export type Sheet = { rows: FieldRow[]; action: string; active: number };
const row = (index: number): FieldRow => ({ key: 'field' + index, label: '', example: '' });
export const blankSheet = (): Sheet => ({ rows: [row(1), row(2)], action: '', active: 0 });
const surfaceId = 'studio_fields';
const reserved = new Set(['__proto__', 'prototype', 'constructor', 'studioVisual']);
const isSteps = (design: A2uiCardDesign) => design.visual === 'progress' || design.visual === 'delivery';
const isChart = (design: A2uiCardDesign) => design.visual === 'trend' || design.visual === 'bars';

function validate(sheet: Sheet, design: A2uiCardDesign) {
  const rows = sheet.rows;
  if (rows.some(r => !/^[a-zA-Z_][\w]{0,39}$/.test(r.key) || reserved.has(r.key))) return '字段名请使用英文、数字或下划线，不能以数字开头或使用保留名称。';
  if (new Set(rows.map(r => r.key)).size !== rows.length) return '字段名不能重复。';
  if (rows.some(r => !r.label.trim())) return '请填好每个字段的显示名称，或移除空行。';
  if (design.layout === 'split' && rows.length < 2) return '双栏至少需要两个字段。';
  if (isSteps(design) && (rows.length < 2 || rows.length > 5 || rows.some(r => r.label.length > 8)))
    return '进度需要 2 至 5 个步骤，步骤名最多 8 个字。';
  if (isChart(design) && (rows.length < 2 || rows.some(r => r.label.length > 16 || !r.example.trim() || !Number.isFinite(Number(r.example)))))
    return '图表至少需要两组数据，名称最多 16 个字，示例值须为数字。';
  return '';
}

/** Manual and AI drafts use the same Basic catalog and the same save endpoint. */
export function compileSheet(sheet: Sheet, title: string, selection: A2uiCardDesign) {
  const design: A2uiCardDesign = { ...selection, visual: selection.visual ?? 'spotlight', layout: selection.layout ?? 'stack' };
  if (design.layout !== 'split') delete design.leftPercent;
  const invalid = validate(sheet, design);
  const nodes: A2uiEnvelope[] = [];
  const data: Record<string, string> = {};
  const body: string[] = [];
  const add = (id: string, component: string, properties: A2uiEnvelope) => {
    nodes.push({ id, component, ...properties });
    return id;
  };
  add('root', 'Card', { child: 'body' });
  add('body', 'Column', { children: body });
  const cells = sheet.rows.map((r, index) => {
    const key = invalid ? 'field' + index : r.key;
    data[key] = r.example;
    return add('cell_' + index, 'Column', { children: [
      add('label_' + index, 'Text', { text: r.label || '字段 ' + (index + 1), variant: 'caption' }),
      add('value_' + index, 'Text', { text: { '@path': '/' + key } }),
    ] });
  });
  if (design.layout === 'split' && cells.length >= 2) {
    const left = design.leftPercent ?? 50;
    const pivot = Math.ceil(cells.length / 2);
    body.push(add('columns', 'Row', { children: [
      add('left', 'Column', { weight: left, children: cells.slice(0, pivot) }),
      add('right', 'Column', { weight: 100 - left, children: cells.slice(pivot) }),
    ] }));
  } else if (design.layout === 'metrics') {
    for (let i = 0; i < cells.length; i += 3) {
      body.push(add('metrics_' + i, 'Row', { justify: 'spaceBetween', children: cells.slice(i, i + 3) }));
    }
  } else body.push(...cells);
  if (sheet.action.trim()) {
    body.push(add('button', 'Button', {
      child: add('button_label', 'Text', { text: sheet.action }), variant: 'primary',
      action: { event: { name: 'card_action', userMessage: sheet.action, context: {} } },
    }));
  }
  const studioVisual: A2uiEnvelope = { value: Array.from(title.trim() || '卡片标题').slice(0, 40).join('') };
  if (!invalid && isSteps(design)) {
    studioVisual.steps = sheet.rows.map(r => r.label);
    studioVisual.activeStep = sheet.active;
  } else if (!invalid && isChart(design)) {
    studioVisual.series = sheet.rows.map(r => Number(r.example));
    studioVisual.captions = sheet.rows.map(r => r.label);
  }
  if (design.styles) {
    // Removing a field or changing layout can also remove its generated nodes.
    const ids = new Set(nodes.map(node => node.id));
    design.styles = Object.fromEntries(Object.entries(design.styles).filter(([id]) => id === 'hero' || ids.has(id)));
  }
  const jsonl = [
    { createSurface: { surfaceId, catalogId: A2UI_V1_BASIC_CATALOG_ID, metadata: { extensions: { studioCard: design } } } },
    { updateComponents: { surfaceId, components: nodes } },
    { updateDataModel: { surfaceId, path: '/', value: { ...data, studioVisual } } },
  ].map(msg => JSON.stringify({ version: '1.0', ...msg })).join('\n');
  return { jsonl, data, invalid };
}

// Only reopen an exact, lossless match in the field editor. Never flatten custom
// templates, hand-edited messages or assistant-produced controls on save.
export function readSheet(jsonl: string, name: string): Sheet | undefined {
  const messages = parseA2uiMessages(jsonl, { strict: true });
  const surface = messages[0]?.createSurface as A2uiEnvelope | undefined;
  if (surface?.surfaceId !== surfaceId || messages.length !== 3) return;
  const nodes = (messages[1]?.updateComponents as A2uiEnvelope)?.components;
  const data = (messages[2]?.updateDataModel as A2uiEnvelope)?.value as A2uiEnvelope;
  if (!Array.isArray(nodes) || !data || nodes.some(n => !n || typeof n.id !== 'string')) return;
  const rows: FieldRow[] = [];
  for (const item of nodes) {
    if (!item.id.startsWith('label_')) continue;
    const path = nodes.find(n => n.id === 'value_' + rows.length)?.text?.['@path'];
    if (typeof path !== 'string' || typeof item.text !== 'string') return;
    const key = path.slice(1);
    const example = data[key];
    if (typeof example !== 'string') return;
    rows.push({ key, label: item.text, example });
  }
  const active = (data.studioVisual as A2uiEnvelope)?.activeStep;
  const action = nodes.find(n => n.id === 'button_label')?.text ?? '';
  if (!rows.length || typeof action !== 'string') return;
  const sheet = { rows, active: typeof active === 'number' ? active : 0, action };
  const rebuilt = compileSheet(sheet, name, cardDesign(messages));
  return !rebuilt.invalid && rebuilt.jsonl === jsonl ? sheet : undefined;
}

export function ManualFields({ sheet, design, allowAction, onChange }: {
  sheet: Sheet;
  design: A2uiCardDesign;
  allowAction: boolean;
  onChange: (sheet: Sheet) => void;
}) {
  const [keys, setKeys] = useState(() => sheet.rows.some(field => !/^field\d+$/.test(field.key)));
  function update(rows: FieldRow[]) {
    const active = rows.indexOf(sheet.rows[sheet.active]);
    onChange({ ...sheet, rows, active: active < 0 ? Math.min(sheet.active, rows.length - 1) : active });
  }
  function move(i: number, to: number) {
    const rows = [...sheet.rows];
    rows.splice(to, 0, ...rows.splice(i, 1));
    update(rows);
  }
  return <>
    <div className="cd-section-heading cd-field-actions">
      <strong>{isSteps(design) ? '步骤与数据' : '数据字段'}</strong>
      <Button variant="ghost" size="sm" aria-pressed={keys} onClick={() => setKeys(!keys)}>
        <Braces />字段名
      </Button>
      <Button variant="ghost" size="sm" disabled={sheet.rows.length >= 24} onClick={() => {
        let n = sheet.rows.length + 1;
        while (sheet.rows.some(r => r.key === 'field' + n)) n++;
        update([...sheet.rows, row(n)]);
      }}><Plus />添加字段</Button>
    </div>
    <div className="cd-data-grid" data-keys={keys}>
      <div><span>显示名称</span>{keys && <span>字段名</span>}<span>{isChart(design) ? '数值' : '示例值'}</span></div>
      {sheet.rows.map((r, i) => (
        <div key={i}>
          {(['label', 'key', 'example'] as const).map((field, col) => field === 'key' && !keys ? null : (
            <Input key={field} aria-label={['显示名称', '字段名', '示例值'][col] + (i + 1)}
              placeholder={['名称', 'key', '填写内容'][col]} value={r[field]} maxLength={field === 'example' ? 400 : 40}
              onChange={event => update(sheet.rows.map((v, index) =>
                index === i ? { ...v, [field]: event.target.value } : v))} />
          ))}
          <div>
            <button aria-label={'上移字段' + (i + 1)} disabled={!i} onClick={() => move(i, i - 1)}><ArrowUp /></button>
            <button aria-label={'下移字段' + (i + 1)} disabled={i === sheet.rows.length - 1} onClick={() => move(i, i + 1)}><ArrowDown /></button>
            <button aria-label={'移除字段' + (i + 1)} disabled={sheet.rows.length === 1}
              onClick={() => update(sheet.rows.filter((_, idx) => idx !== i))}><Trash2 /></button>
          </div>
        </div>
      ))}
    </div>
    {isSteps(design) && <Field label="当前步骤">
      <Select aria-label="当前步骤" value={sheet.active} onValueChange={v => onChange({ ...sheet, active: Number(v) })}>
        {sheet.rows.map((r, i) => <option key={i} value={i}>{r.label || '步骤 ' + (i + 1)}</option>)}
      </Select>
    </Field>}
    {allowAction && <label className="cd-action-field">按钮文字
      <Input aria-label="操作按钮文字" value={sheet.action} maxLength={40}
        placeholder="选填，如「查看详情」" onChange={e => onChange({ ...sheet, action: e.target.value })} />
    </label>}
  </>;
}
