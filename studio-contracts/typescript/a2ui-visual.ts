// A small DOM adapter shared by the two A2UI hosts. Only the Studio extension
// is painted here. The Basic catalog still owns all controls and events.
import { z } from 'zod';
import { a2uiCardDesignSchema, type A2uiElementStyle } from './a2ui.ts';
import { cardArtwork } from './a2ui-artwork.ts';

export { cardArtwork };

const short = (limit: number) => z.string().refine(value => Array.from(value).length <= limit);
export const studioVisualSchema = z.object({
  label: short(24).optional(),
  value: z.union([short(40), z.number()]).optional(),
  detail: short(60).optional(),
  steps: z.array(short(8)).min(2).max(5).optional(),
  activeStep: z.int().min(0).max(4).optional(),
  series: z.array(z.number()).min(2).max(32).optional(),
  captions: z.array(short(16)).min(2).max(32).optional(),
}).strict().refine(v =>
  (v.activeStep === undefined || v.activeStep < (v.steps?.length ?? 0)) &&
  (!v.captions || v.captions.length === v.series?.length)
);

type VisualData = z.infer<typeof studioVisualSchema>;

function element<K extends keyof HTMLElementTagNameMap>(name: K, className: string, text?: string) {
  const node = document.createElement(name);
  node.className = className;
  if (text) node.textContent = text;
  return node;
}

function progress(steps: string[], active?: number, numbered = false) {
  const list = element('ol', 'sv-steps');
  list.setAttribute('aria-label', '进度步骤');
  for (const [i, label] of steps.entries()) {
    const done = active !== undefined && i < active;
    const item = element('li', done ? 'sv-done' : '');
    if (i === active) item.setAttribute('aria-current', 'step');
    const dot = element('i', 'sv-marker', done ? '✓' : numbered ? String(i + 1) : '');
    dot.setAttribute('aria-hidden', 'true');
    item.append(dot, element('span', '', label));
    list.append(item);
  }
  return list;
}

// Keep chart geometry independent of labels. Even extreme finite inputs must
// yield finite coordinates. Each segment ends at a real sample, without overshoot.
export function seriesPoints(values: number[]) {
  const scale = Math.max(...values.map(Math.abs)) || 1;
  const normalized = values.map(n => n / scale);
  const min = Math.min(...normalized);
  const range = Math.max(...normalized) - min;
  return normalized.map((n, i) => ({
    x: 100 * i / (values.length - 1),
    y: range ? 90 - (n - min) / range * 79 : 50,
  }));
}

function trend(series: number[], captions?: string[]) {
  const chart = element('div', 'sv-chart');
  const points = seriesPoints(series);
  let line = 'M0 ' + points[0].y;
  for (let i = 1; i < points.length; i++) {
    const a = points[i - 1], b = points[i];
    const mid = (a.x + b.x) / 2;
    line += ` C${mid} ${a.y} ${mid} ${b.y} ${b.x} ${b.y}`;
  }
  const ns = 'http://www.w3.org/2000/svg';
  const svg = document.createElementNS(ns, 'svg');
  svg.setAttribute('viewBox', '0 0 100 100');
  svg.setAttribute('preserveAspectRatio', 'none');
  svg.setAttribute('aria-hidden', 'true');
  for (const area of [true, false]) {
    const path = document.createElementNS(ns, 'path');
    path.setAttribute('d', area ? line + ' V100 H0 Z' : line);
    path.setAttribute('class', area ? 'sv-fill' : 'sv-curve');
    svg.append(path);
  }
  chart.append(svg);
  const marker = element('span', 'sv-tooltip');
  const track = element('input', 'sv-track');
  track.type = 'range';
  track.min = '0';
  track.max = track.value = String(points.length - 1);
  track.setAttribute('aria-label', '查看各期数据');
  const select = (index: number) => {
    const {x,y} = points[index];
    chart.style.setProperty('--sv-x', x + '%');
    chart.style.setProperty('--sv-y', y + '%');
    marker.style.top = y < 36 ? 'calc(var(--sv-y) + 10px)' : 'calc(var(--sv-y) - 38px)';
    marker.textContent = (captions?.[index] ?? '第 ' + (index + 1) + ' 项') + '  ·  ' + series[index].toLocaleString('zh-CN', {maximumSignificantDigits: 15});
    track.setAttribute('aria-valuetext', marker.textContent);
  };
  select(points.length - 1);
  track.oninput = () => select(track.valueAsNumber);
  track.onpointermove = e => {
    if (e.pointerType !== 'mouse') return;
    track.value = String(Math.round(e.offsetX / Math.max(1, track.clientWidth) * (points.length - 1)));
    select(track.valueAsNumber);
  };
  chart.append(track, element('i', 'sv-point'), marker);
  if (captions) {
    const labels = element('div', 'sv-axis');
    const ticks = new Set([0, ...(series.length > 3 ? [Math.floor(series.length / 2)] : []), series.length - 1]);
    for (const i of ticks) labels.append(element('span', '', captions[i]));
    chart.append(labels);
  }
  return chart;
}

// Normalize before subtracting so opposite finite extremes never overflow.
// Both sides share a zero line. A zero observation has a genuinely empty bar.
export function barLayout(series: number[]) {
  const scale = Math.max(...series.map(Math.abs)) || 1;
  const values = series.map(n => n / scale);
  const max = Math.max(...values, 0);
  const range = max - Math.min(...values, 0);
  const baseline = range ? max / range * 100 : 50;
  return {
    baseline,
    bars: values.map(n => {
      const height = range ? Math.abs(n) / range * 100 : 0;
      return { top: n > 0 ? Math.max(0, baseline - height) : baseline, height };
    }),
  };
}

function bars(series: number[], captions?: string[]) {
  const panel = element('div', 'sv-bars');
  const readout = element('div', 'sv-bar-readout');
  const chart = element('div', 'sv-bar-plot');
  const { baseline, bars } = barLayout(series);
  chart.style.setProperty('--sv-zero', baseline + '%');
  const columns = bars.map(({ top, height }, i) => {
    const slot = element('div', 'sv-bar-slot');
    const bar = element('i', series[i] < 0 ? 'sv-bar sv-negative' : 'sv-bar');
    bar.style.top = top + '%';
    bar.style.height = height + '%';
    slot.append(bar);
    if (captions && (series.length <= 5 || i === 0 || i === series.length - 1 || i === Math.floor(series.length / 2))) {
      slot.append(element('span', 'sv-bar-caption', captions[i]));
    }
    slot.setAttribute('aria-hidden', 'true');
    chart.append(slot);
    return slot;
  });
  if (captions) chart.classList.add('sv-with-axis');
  const track = element('input', 'sv-track');
  track.type = 'range';
  track.min = '0';
  track.max = String(series.length - 1);
  track.setAttribute('aria-label', '查看各柱数值');
  readout.setAttribute('aria-hidden', 'true');
  let previous = -1;
  function select(index: number) {
    if (index === previous) return;
    columns[previous]?.classList.remove('sv-selected');
    columns[index].classList.add('sv-selected');
    previous = index;
    track.value = String(index);
    const label = captions?.[index]?.trim() || '第 ' + (index + 1) + ' 项';
    const value = String(series[index]);
    readout.replaceChildren(element('span', '', label), element('strong', '', value));
    track.setAttribute('aria-valuetext', label + '，' + value);
  }
  const inspect = (e: PointerEvent) => {
    const rect = chart.getBoundingClientRect();
    if (!rect.width) return;
    const index = Math.floor((e.clientX - rect.left) / rect.width * series.length);
    select(Math.max(0, Math.min(index, series.length - 1)));
  };
  // Position the thumb over whole columns, including the half-width ends.
  // Keep native keyboard, screen-reader and switch control on the range.
  track.onpointerdown = e => {
    if (!e.isPrimary || e.button !== 0) return;
    e.preventDefault();
    track.focus({ preventScroll: true });
    track.setPointerCapture(e.pointerId);
    inspect(e);
  };
  track.onpointermove = e => {
    if (e.pointerType === 'mouse' || track.hasPointerCapture(e.pointerId)) inspect(e);
  };
  track.oninput = () => select(track.valueAsNumber);
  select(series.length - 1);
  chart.append(track);
  panel.append(readout, chart);
  return panel;
}

interface DataSource {
  subscribe(path: string, change: (value: unknown) => void): { value: unknown; unsubscribe(): void };
}

const shadows = {
  none: 'none',
  soft: '0 3px 12px #10244213',
  raised: '0 10px 26px -4px #10244229, 0 2px 5px #1024420d',
};

// Pick foreground by the less legible end of the gradient when no ink was specified.
function luminance(hex: string) {
  const [r, g, b] = [1, 3, 5].map(index => {
    const channel = parseInt(hex.slice(index, index + 2), 16) / 255;
    return channel <= 0.04045 ? channel / 12.92 : ((channel + 0.055) / 1.055) ** 2.4;
  });
  return r * 0.2126 + g * 0.7152 + b * 0.0722;
}

function inkFor(from: string, to = from) {
  const a = luminance(from), b = luminance(to);
  const white = 1.05 / (Math.max(a, b) + 0.05);
  const black = (Math.min(a, b) + 0.05) / 0.05;
  return white >= black ? '#ffffff' : '#000000';
}

// Only explicit, validated fields are mapped to CSS. Never pass the design through
// as a style object, selector, or stylesheet. The SDK keeps its own event handlers.
function paint(node: HTMLElement, value: A2uiElementStyle, kind: string, shell = false) {
  const { background, gradientTo, radius, shadow, borderColor, padding, align, gap, fontSize, fontWeight } = value;
  const style = node.style;
  const fill = background ?? gradientTo;
  const ink = value.color ?? (fill && inkFor(fill, gradientTo));
  if (fill) style.background = background && gradientTo
    ? `linear-gradient(${value.angle ?? 135}deg, ${background}, ${gradientTo})` : fill;
  if (ink) {
    style.color = ink;
    style.setProperty('--a2ui-text-color-text', ink);
    style.setProperty('--a2ui-text-caption-color', ink);
    style.setProperty('--a2ui-icon-color', ink);
    if (kind === 'Button') {
      style.setProperty('--a2ui-color-on-primary', ink);
      style.setProperty('--a2ui-color-on-secondary', ink);
    }
    if (kind === 'Hero') {
      style.setProperty('--sv-ink', ink);
      style.setProperty('--sv-secondary', ink);
      node.dataset.svInk = '';
    }
  }
  if (!shell) {
    if (radius !== undefined) {
      style.borderRadius = radius + 'px';
      // Full-bleed child backgrounds must follow the Card's outer corners.
      if (kind === 'Card' && radius > 0) style.overflow = 'clip';
    }
    if (shadow) style.boxShadow = shadows[shadow];
    if (borderColor) style.border = '1px solid ' + borderColor;
  } else {
    // The hero and body share a single outer frame, including its rounded corners.
    style.borderRadius = '0';
  }
  if (padding !== undefined) style.padding = padding + 'px';
  if (gap !== undefined) {
    style.gap = gap + 'px';
    if (kind === 'Hero') style.setProperty('--sv-copy-gap', gap + 'px');
    if (kind === 'Card') node.dataset.svGap = '';
  }
  if (align) {
    style.textAlign = align;
    if (kind === 'Row' || kind === 'Column') {
      const flex = { left: 'flex-start', center: 'center', right: 'flex-end' };
      style.setProperty(kind === 'Row' ? 'justify-content' : 'align-items', flex[align]);
    }
  }
  if (fontSize !== undefined) {
    style.fontSize = fontSize + 'px';
    for (const size of ['xs', 's', 'm', 'l', 'xl', '2xl']) style.setProperty('--a2ui-font-size-' + size, fontSize + 'px');
    if (kind === 'Icon') style.setProperty('--a2ui-icon-size', fontSize + 'px');
    if (kind === 'Hero') node.dataset.svSize = '';
  }
  if (fontWeight !== undefined) {
    style.fontWeight = String(fontWeight);
    node.dataset.svWeight = '';
  }
  if (kind === 'Text' && (align || fill || padding !== undefined || borderColor)) style.display = 'block';
  if (kind === 'Row' || kind === 'Column') {
    style.minWidth = '0';
    style.boxSizing = 'border-box';
  }
}

type BasicElement = HTMLElement & {
  node?: { componentId: string; type: string };
  context?: { componentModel?: { id: string; type: string } };
  updateComplete?: Promise<boolean>;
  addController?: (controller: { hostUpdated(): void }) => void;
};

function componentId(element: BasicElement) {
  return element.node?.componentId ?? element.context?.componentModel?.id;
}

function paintComponent(element: BasicElement, style: A2uiElementStyle, hasHeader: boolean) {
  const kind = element.node?.type ?? element.context?.componentModel?.type;
  if (!kind) return;
  const target = kind === 'TextField' ? element.querySelector(':scope > input, :scope > textarea')
    : ['Card', 'Text', 'Button', 'List', 'Tabs', 'Image', 'Divider'].includes(kind)
      ? element.firstElementChild : element;
  if (!(target instanceof HTMLElement)) return;
  // Lit can reuse an existing node for another tab with the same tag. Preserve
  // SDK-owned flex weights and any styles it updates independently of the paint.
  const prior = new Map(Array.from(target.style, key => [key, target.style.getPropertyValue(key)] as const));
  paint(target, style, kind, hasHeader && kind === 'Card' && componentId(element) === 'root');
  const changed = Array.from(target.style).filter(key => target.style.getPropertyValue(key) !== prior.get(key));
  return () => {
    for (const key of changed) target.style.setProperty(key, prior.get(key) ?? '');
    delete target.dataset.svWeight;
    delete target.dataset.svGap;
  };
}

/** The Basic catalog uses light DOM. Its flex containers own their own layout,
 * while leaf components render a semantic child (notably Text is display:contents).
 * Subscribe on one surface so repeated template rows and late tab contents work. */
export function bindComponentStyles(raw: unknown, connectedEvent: string) {
  const styles = a2uiCardDesignSchema.safeParse(raw).data?.styles ?? {};
  return (host: HTMLDivElement | null) => {
    if (!host) return;
    let active = true;
    const seen = new WeakSet<BasicElement>();
    function connect(element: BasicElement) {
      if (!element.localName.startsWith('a2ui-') || element.closest('.studio-card') !== host) return;
      if (seen.has(element) || !componentId(element)) return;
      seen.add(element);
      let previous: string | undefined;
      let restore: (() => void) | undefined;
      const apply = () => {
        const id = componentId(element);
        if (!active || !id || id === previous) return;
        previous = id;
        restore?.();
        restore = undefined;
        element.dataset.studioComponentId = id;
        if (!Object.hasOwn(styles, id)) return;
        // The connection event may precede the initial Lit render.
        Promise.resolve(element.updateComplete).then(() => {
          if (!active || componentId(element) !== id || element.closest('.studio-card') !== host) return;
          const hasHeader = !!host?.querySelector(':scope > .sv-hero:not(:empty)');
          if (id !== 'hero' || !hasHeader) restore = paintComponent(element, styles[id], hasHeader);
        }, () => { /* The SDK reports component errors through Surface.onError. */ });
      };
      apply();
      if (element.closest('[role=tabpanel]')) element.addController?.({ hostUpdated: apply });
    }
    const connected = (event: Event) => {
      const element = event.composedPath()[0];
      if (element instanceof HTMLElement) connect(element);
    };
    host.addEventListener(connectedEvent, connected);
    // A ref can mount after the root's first connection, including React StrictMode.
    host.querySelectorAll<BasicElement>('*').forEach(connect);
    return () => {
      active = false;
      host.removeEventListener(connectedEvent, connected);
    };
  };
}

/** Bind once per surface, independently of React render cycles and A2UI form edits. */
export function bindCardVisual(raw: unknown, model: DataSource) {
  const design = a2uiCardDesignSchema.safeParse(raw).data;
  const visual = design?.visual;
  if (!visual) return;
  return (node: HTMLDivElement | null) => {
    if (!node) return;
    function draw(data: unknown) {
      if (!node) return;
      const v: VisualData = studioVisualSchema.safeParse(data).data ?? {};
      const copy = element('div', 'sv-copy');
      if (v.label?.trim()) copy.append(element('span', 'sv-label', v.label));
      if (v.value !== undefined && String(v.value).trim()) copy.append(element('strong', 'sv-value', String(v.value)));
      if (v.detail?.trim()) copy.append(element('span', 'sv-detail', v.detail));
      node.replaceChildren();
      node.dataset.visual = visual;
      if (copy.hasChildNodes()) node.append(copy);
      if (v.steps?.every(step => step.trim()) && (visual === 'progress' || (visual === 'delivery' && v.activeStep !== undefined))) {
        node.append(progress(v.steps, v.activeStep, visual === 'progress'));
      }
      if (visual === 'trend' && v.series) node.append(trend(v.series, v.captions));
      if (visual === 'bars' && v.series) node.append(bars(v.series, v.captions));
    }
    const subscription = model.subscribe('/studioVisual', draw);
    draw(subscription.value);
    node.dataset.studioComponentId = 'hero';
    if (design.styles?.hero) paint(node, design.styles.hero, 'Hero');
    return () => subscription.unsubscribe();
  };
}

export function artworkStyle(design: unknown, variables: Record<string, string>) {
  const card = a2uiCardDesignSchema.safeParse(design).data;
  const visual = card?.visual;
  const root = card?.styles?.root;
  if (root?.radius !== undefined) variables['--sv-shell-radius'] = root.radius + 'px';
  if (root?.borderColor) variables['--sv-shell-border'] = root.borderColor;
  if (root?.shadow) variables['--sv-shell-shadow'] = shadows[root.shadow];
  if (visual && visual !== 'progress' && visual !== 'bars' && visual !== 'plain' && visual !== 'trend') {
    variables['--sv-art'] = cardArtwork(visual, variables['--a2ui-color-primary'], variables['--a2ui-color-accent']);
  }
  return variables;
}
