import { Check, Columns2, LayoutGrid, Rows3, WandSparkles } from 'lucide-react';
import { cardArtwork } from '@agent-studio/contracts/a2ui-visual';
import type { A2uiCardDesign } from '@agent-studio/contracts/a2ui';

const palettes = [
  ['海蓝', '#2456c9', '#19b3ae'],
  ['松绿', '#087963', '#7fb85c'],
  ['紫藤', '#6745ac', '#dd7493'],
  ['暖橙', '#c3501b', '#efa635'],
  ['墨色', '#263349', '#8996ab'],
] as const;
const visuals = [
  ['delivery', '配送', '#2563eb', '#2da8ef'],
  ['receipt', '凭证', '#087963', '#38b790'],
  ['trend', '趋势', '#6745ac', '#ea795d'],
  ['spotlight', '聚焦', '#4338a8', '#da7983'],
  ['calendar', '日程', '#4661d3', '#5caff8'],
  ['ticket', '票券', '#c65328', '#ffbb62'],
  ['profile', '名片', '#8655c9', '#ec9bdf'],
  ['progress', '进度', '#1b7988', '#36a2cb'],
  ['bars', '柱图', '#3b55a5', '#0cabc2'],
  ['notice', '提醒', '#ba5c14', '#ffbe52'],
  ['plain', '简洁', '#526072', '#9cabc5'],
] as const;
const layouts = [
  [undefined, '自动', WandSparkles],
  ['stack', '纵向', Rows3],
  ['split', '双栏', Columns2],
  ['metrics', '多指标', LayoutGrid],
] as const;
const ratios = [30, 40, 50, 60, 70] as const;

export function DesignControls({ design, primary, onChange }: {
  design: A2uiCardDesign;
  primary: string;
  onChange: (patch: A2uiCardDesign) => void;
}) {
  const color = design.primaryColor ?? primary;
  const accent = design.accentColor ?? color;
  return (
    <>
      <div className="cd-section-heading">
        <strong>卡片配色</strong>
        <button type="button" onClick={() => onChange({ primaryColor: undefined, accentColor: undefined })}>
          跟随空间
        </button>
      </div>
      <div className="cd-colors">
        <div className="cd-palette" aria-label="推荐配色">
          {palettes.map(([label, main, second]) => (
            <button type="button" key={label} title={label} aria-label={label}
              aria-pressed={color === main && accent === second}
              style={{ background: `linear-gradient(135deg, ${main} 60%, ${second} 60%)` }}
              onClick={() => onChange({ primaryColor: main, accentColor: second })} />
          ))}
        </div>
        <div className="cd-custom-colors">
          {([['primaryColor', '主色', color], ['accentColor', '辅色', accent]] as const).map(([key, label, value]) => (
            <label key={key} title={value}>
              <input type="color" aria-label={label} value={value} onChange={e => onChange({ [key]: e.target.value })} />
              {label}
            </label>
          ))}
        </div>
      </div>
      <div className="cd-section-heading">
        <strong>预设卡头</strong>
        <button type="button" aria-pressed={!design.visual} onClick={() => onChange({ visual: undefined })}>
          {!design.visual && <Check />}助手选择
        </button>
      </div>
      <div className="cd-visuals">
        {visuals.map(([kind, label, base, second]) => (
          <button key={kind} type="button" aria-pressed={kind === design.visual} onClick={() => onChange({ visual: kind })}>
            <span data-kind={kind} aria-hidden="true"
              style={kind === 'trend' || kind === 'plain' || kind === 'progress' || kind === 'bars' ? undefined : { backgroundImage: cardArtwork(kind, base, second) }}>
              {kind === 'bars' && <svg width="48" height="32" viewBox="0 0 48 32" fill="#829cf5">
                <rect x="3" y="15" width="8" height="15" rx="2"/><rect x="14" y="5" width="8" height="25" rx="2"/>
                <rect x="25" y="11" width="8" height="19" rx="2"/><rect x="36" y="2" width="8" height="28" rx="2" fill="#6be3da"/>
              </svg>}
              {kind === 'progress' && <svg width="52" height="26" viewBox="0 0 52 26" fill="#168776">
                <rect x="2" y="5" width="48" height="6" rx="3" fill="#bdded5"/><rect x="2" y="5" width="33" height="6" rx="3"/>
                {[5,19,33,47].map(x => <circle key={x} cx={x} cy="19" r="3" opacity={x > 33 ? .2 : 1} />)}
              </svg>}
              {kind === 'trend' && <svg width="56" height="30" viewBox="0 0 56 30">
                <path d="M0 24C9 25 9 9 19 15S31 16 36 10S45 16 56 3V30H0Z" fill="#ffb799" opacity=".28"/>
                <path d="M0 24C9 25 9 9 19 15S31 16 36 10S45 16 56 3" fill="none" stroke="#ffb799" strokeWidth="2"/>
              </svg>}
            </span>
            {label}
          </button>
        ))}
      </div>
      <strong>数据布局</strong>
      <div className="cd-layouts">
        {layouts.map(([layout, label, Icon]) => (
          <button type="button" key={label} aria-pressed={layout === design.layout}
            onClick={() => onChange({ layout, leftPercent: layout === 'split' ? design.leftPercent ?? 50 : undefined })}>
            <Icon />{label}
          </button>
        ))}
      </div>
      {design.layout === 'split' && (
        <>
        <div className="cd-ratios" aria-label="左右数据比例">
          <span>左右比例</span>
          {ratios.map(leftPercent => (
            <button key={leftPercent} type="button" aria-pressed={leftPercent === (design.leftPercent ?? 50)}
              onClick={() => onChange({ layout: 'split', leftPercent })}>
              {leftPercent / 10}∶{(100 - leftPercent) / 10}
            </button>
          ))}
        </div>
        <label className="cd-split-range">
          <span>左栏 {design.leftPercent ?? 50}%</span>
          <input aria-label="自定义左栏占比" type="range" min={10} max={90} value={design.leftPercent ?? 50}
            onChange={e => onChange({ layout: 'split', leftPercent: Number(e.target.value) })} />
          <span>右栏 {100 - (design.leftPercent ?? 50)}%</span>
        </label>
        </>
      )}
    </>
  );
}
