import { useLayoutEffect, useRef, useState } from 'react';
import { ArrowDown, ArrowUp, ChevronDown, RotateCcw, SlidersHorizontal, X } from 'lucide-react';
import type { A2uiCardDesign, A2uiElementStyle, A2uiEnvelope } from '@agent-studio/contracts/a2ui';
import { Select } from '@/shared/ui';
import { cardComponents } from './cardDraft';
import './styles/card-style-editor.css';

type Styles = NonNullable<A2uiCardDesign['styles']>;
const names: Record<string, string> = {
  Card: '卡片', Column: '纵向分组', Row: '横向分组', Text: '文字', Button: '按钮',
  TextField: '输入框', Image: '图片', CheckBox: '复选框', Icon: '图标', Divider: '分隔线',
  ChoicePicker: '选择项', Tabs: '标签页', List: '列表', Slider: '滑块', DateTimeInput: '日期时间',
};
const colors = [
  ['background', '背景', '#ffffff'], ['gradientTo', '渐变终点', '#8ec5ef'],
  ['color', '文字', '#172239'], ['borderColor', '描边', '#d5ddea'],
] as const;
const numbers = [
  ['radius', '圆角', 0, 48], ['padding', '内边距', 0, 48],
  ['gap', '间距', 0, 40], ['fontSize', '字号', 10, 64],
  ['angle', '渐变角度', 0, 360],
] as const;

function describe(id: string, node: A2uiEnvelope) {
  const kind = String(node.component);
  const text = node.text;
  const caption = typeof text === 'string' ? text :
    text && typeof text === 'object' && '@path' in text ? String(text['@path']) : '';
  return (id === 'root' ? '卡片主体' : names[kind] ?? kind) + ' · ' + (caption.trim().slice(0, 20) || id);
}

function Shade({ label, value, fallback, set }: {
  label: string; value?: string; fallback: string; set: (next?: string) => void;
}) {
  const [input, setInput] = useState<string>();
  const edit = (raw: string) => {
    const hex = raw.trim().replace(/^#/, '');
    setInput(raw);
    if (/^[\da-fA-F]{6}$/.test(hex)) set('#' + hex);
    if (!raw) set();
  };
  return <div className="cd-shade">
    <span>{label}</span>
    <div>
      <input type="color" aria-label={label + '取色'} value={value ?? fallback} onChange={e => set(e.target.value)}/>
      <input type="text" aria-label={label + '色值'} maxLength={7} placeholder="自动" spellCheck={false}
        value={input ?? value ?? ''} onChange={e => edit(e.target.value)}
        onBlur={() => setInput(undefined)} onKeyDown={e => { if (e.key === 'Enter') e.currentTarget.blur(); }}/>
      {value && <button type="button" aria-label={'清除' + label} onClick={() => set()}><X /></button>}
    </div>
  </div>;
}

type Arrange = (id: string, change: 'Row' | 'Column' | string[]) => void;

function Arrangement({ id, nodes, split, onArrange }: {
  id: string; nodes: Map<string, A2uiEnvelope>; split: boolean; onArrange: Arrange;
}) {
  const eligible = (node: A2uiEnvelope) => Array.isArray(node.children) &&
    (node.component === 'Row' || node.component === 'Column') && node.children.length > 1 &&
    node.children.every(child => typeof child === 'string') &&
    // The two-column editor owns this row and its weights.
    !(split && node.children.length === 2 && node.children.every(child => nodes.get(child)?.component === 'Column'));
  const group = nodes.get(id);
  const parents = [...nodes.values()].filter(n => eligible(n) && (n.children as string[]).includes(id));
  const parent = parents.length === 1 ? parents[0] : undefined;
  const siblings = (parent?.children ?? []) as string[];
  const index = siblings.indexOf(id);
  const changeDirection = group && eligible(group);
  function move(delta: number) {
    const next = [...siblings];
    [next[index], next[index + delta]] = [next[index + delta], next[index]];
    onArrange(String(parent?.id), next);
  }
  if (!parent && !changeDirection) return null;
  return <div className="cd-arrange">
    {changeDirection && <div className="cd-view-toggle">
      <button type="button" aria-pressed={group.component === 'Column'} onClick={() => onArrange(id, 'Column')}>纵向排列</button>
      <button type="button" aria-pressed={group.component === 'Row'} onClick={() => onArrange(id, 'Row')}>横向排列</button>
    </div>}
    {parent && <div className="cd-view-toggle">
      <button type="button" disabled={index === 0} onClick={() => move(-1)}><ArrowUp />前移</button>
      <button type="button" disabled={index === siblings.length - 1} onClick={() => move(1)}><ArrowDown />后移</button>
    </div>}
  </div>;
}

export function CardStyleEditor({ design, messages, picked, onChange, onArrange }: {
  design: A2uiCardDesign; messages: A2uiEnvelope[]; picked?: { id: string };
  onChange: (styles: Styles) => void;
  onArrange?: Arrange;
}) {
  const panel = useRef<HTMLDetailsElement>(null);
  const [selected, setSelected] = useState('root');
  const nodes = cardComponents(messages);
  const targets = new Map<string, string>();
  for (const [id, node] of nodes) {
    if (/^[A-Za-z_][a-zA-Z0-9_]{0,63}$/.test(id) && !['__proto__', 'prototype', 'constructor'].includes(id))
      targets.set(id, describe(id, node));
  }
  if (design.visual && design.visual !== 'plain') targets.set('hero', '视觉卡头');
  useLayoutEffect(() => {
    const section = panel.current;
    if (!picked || !section) return;
    setSelected(picked.id);
    section.open = true;
    // Scroll only the configuration pane. The preview must stay under the pointer.
    const scroller = section.closest<HTMLElement>('.cd-settings');
    if (scroller) {
      const distance = section.getBoundingClientRect().top - scroller.getBoundingClientRect().top;
      scroller.scrollTop += distance - 8;
    }
  }, [picked]);
  if (!targets.size) return null;
  const id = targets.has(selected) ? selected : [...targets.keys()][0];
  const styles = design.styles ?? {};
  const edited = Object.hasOwn(styles, id);
  const current: A2uiElementStyle = edited ? styles[id] : {};
  const count = Object.keys(styles).length;

  function update(change: A2uiElementStyle | null) {
    const next = { ...styles };
    const style = change ? { ...current, ...change } : {};
    for (const key of Object.keys(style) as (keyof A2uiElementStyle)[]) {
      if (style[key] === undefined) delete style[key];
    }
    if (Object.keys(style).length) next[id] = style;
    else delete next[id];
    onChange(next);
  }

  return <details ref={panel} className="cd-disclosure cd-style-editor">
    <summary><SlidersHorizontal />自由搭配 <small>{count ? '已设计 ' + count + ' 个区块' : '按区块调整样式'}</small><ChevronDown /></summary>
    <div className="cd-style-target">
      <Select aria-label="设计区块" value={id} onValueChange={setSelected}>
        {[...targets].map(([key, label]) => <option key={key} value={key}>{label}</option>)}
      </Select>
      <button type="button" disabled={!edited} onClick={() => update(null)}><RotateCcw />重置区块</button>
    </div>
    {onArrange && <Arrangement id={id} nodes={nodes} split={design.layout === 'split'} onArrange={onArrange} />}
    {count >= 64 && !edited ? <p role="alert">已自定义 64 个区块，请先重置一个区块。</p> :
    <div className="cd-style-grid" key={id}>
      {colors.map(([key, label, fallback]) =>
        <Shade key={key} label={label} value={current[key]} fallback={fallback}
          set={value => update(key === 'gradientTo' && !value ? { gradientTo: undefined, angle: undefined } :
            key === 'gradientTo' && value && !current.background ? { background: '#ffffff', gradientTo: value } :
            { [key]: value })} />)}
      {numbers.map(([key, label, min, max]) => {
        if (key === 'angle' && !current.gradientTo) return null;
        const value = current[key];
        return <div className="cd-style-number" key={key}>
          <span>{label}</span>
          <input type="range" min={min} max={max} aria-label={label} value={value ?? (key === 'angle' ? 135 : min)}
            onChange={e => update({ [key]: Number(e.target.value) })}/>
          <button type="button" aria-label={'重置' + label} disabled={value === undefined}
            onClick={() => update({ [key]: undefined })}>
            {value === undefined ? '自动' : String(value) + (key === 'angle' ? '°' : '')}
          </button>
        </div>;
      })}
      <label>字重<Select aria-label="字重" value={current.fontWeight ?? ''}
        onValueChange={v => update({ fontWeight: v ? Number(v) as A2uiElementStyle['fontWeight'] : undefined })}>
        <option value="">跟随组件</option>
        {[400, 500, 600, 700, 800].map(n => <option key={n} value={n}>{n}</option>)}
      </Select></label>
      <label>对齐<Select aria-label="对齐" value={current.align ?? ''}
        onValueChange={v => update({ align: v as A2uiElementStyle['align'] || undefined })}>
        <option value="">跟随组件</option><option value="left">居左</option><option value="center">居中</option><option value="right">居右</option>
      </Select></label>
      <label>阴影<Select aria-label="阴影" value={current.shadow ?? ''}
        onValueChange={v => update({ shadow: v as A2uiElementStyle['shadow'] || undefined })}>
        <option value="">跟随组件</option><option value="none">无</option><option value="soft">柔和</option><option value="raised">立体</option>
      </Select></label>
    </div>}
  </details>;
}
