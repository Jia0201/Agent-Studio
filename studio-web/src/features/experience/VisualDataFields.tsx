import { ChartColumn, ChevronDown, ListChecks, Plus, Trash2 } from 'lucide-react';
import { Button, Input, Select } from '@/shared/ui';
import type { A2uiCardDesign } from '@agent-studio/contracts/a2ui';
import type { draftPreview } from './cardDraft';

type Visual = NonNullable<ReturnType<typeof draftPreview>['data']>;

export function VisualDataFields({ kind, data = {}, onChange }: {
  kind: A2uiCardDesign['visual'];
  data?: Visual;
  onChange: (patch: Visual) => void;
}) {
  const chart = kind === 'bars' || kind === 'trend';
  if (!chart && kind !== 'delivery' && kind !== 'progress') return null;
  const labels = chart ? data.captions ?? (data.series ?? []).map(() => '') : data.steps ?? [];
  const rawSeries = data.series ?? [];
  const series = chart ? labels.map((_, i) => rawSeries[i] ?? 0) : rawSeries;
  const active = data.activeStep ?? 0;
  const label = chart ? '数据点' : '步骤';
  const count = labels.length;
  function add() {
    const amount = count ? 1 : 2;
    if (chart) {
      onChange({ series: [...series, ...Array(amount).fill(0)], captions: [...labels, ...Array(amount).fill('')] });
    } else {
      onChange({ steps: [...labels, ...Array.from({length: amount}, (_, i) => '步骤 ' + (count + i + 1))], activeStep: active });
    }
  }
  function remove(index: number) {
    const rest = labels.filter((_, i) => i !== index);
    if (chart) onChange({ captions: rest, series: series.filter((_, i) => i !== index) });
    else onChange({ steps: rest, activeStep: Math.min(rest.length - 1, active > index ? active - 1 : active) });
  }
  return (
    <details className="cd-disclosure cd-visual-data">
      <summary>{chart ? <ChartColumn /> : <ListChecks />}{chart ? '图表数据' : '进度步骤'}
        <small>{count ? count + (chart ? ' 组' : ' 步') : '尚未设置'}</small><ChevronDown /></summary>
      <div className="cd-data-grid">
        {labels.map((text, i) => (
          <div key={i}>
            <Input value={text} maxLength={chart ? 16 : 8} aria-label={label + '名称' + (i + 1)}
              placeholder={chart ? '标签（可选）' : '步骤名称'} onChange={e => {
                const next = labels.map((s, n) => n === i ? e.target.value : s);
                onChange(chart ? { captions: next } : { steps: next, activeStep: active });
              }} />
            {chart && <Input type="number" step="any" value={series[i]} aria-label={'图表数值' + (i + 1)}
              onChange={e => onChange({ series: series.map((value, n) => n === i ? Number(e.target.value) : value) })} />}
            <button type="button" aria-label={'移除' + label + (i + 1)} disabled={count <= 2} onClick={() => remove(i)}><Trash2 /></button>
          </div>
        ))}
      </div>
      <div className="cd-section-heading">
        <Button size="sm" disabled={count >= (chart ? 32 : 5)} onClick={add}><Plus />添加{label}</Button>
        {!chart && count > 0 && <Select aria-label="当前步骤" value={data.activeStep ?? ''}
          onValueChange={v => onChange({ activeStep: Number(v) })}>
          <option disabled value="">当前步骤</option>
          {labels.map((text, i) => <option key={i} value={i}>{text || '步骤 ' + (i + 1)}</option>)}
        </Select>}
      </div>
    </details>
  );
}
