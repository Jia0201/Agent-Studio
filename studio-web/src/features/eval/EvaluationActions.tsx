import { useId } from 'react';
import { ArrowUpRight } from 'lucide-react';
import './evaluation-actions.css';

const actions = [
  { id: 'generate', label: '生成评测集', hint: '根据文档生成并扩写问题', Art: SampleFlask },
  { id: 'new', label: '新建评测集', hint: '手动编写问题和参考回答', Art: CaseSheet },
  { id: 'import', label: '导入 YAML/ADK', hint: '复用现有评测数据', Art: ImportTray },
  { id: 'mine', label: '从 Trace 挖掘', hint: '从调用记录提取回归用例', Art: TraceLens },
] as const;

export type Authoring = typeof actions[number]['id'];

export function EvaluationActions({ disabled, onBegin }: {
  disabled: boolean;
  onBegin: (action: Authoring) => void;
}) {
  const id = useId();
  return <section className="evalc-author" aria-label="创建评测集">
    {actions.map(({ id: mode, label, hint, Art }) => {
      const paint = id + mode;
      return <button type="button" className="evalc-action" key={mode} data-action={mode}
        aria-label={label} aria-describedby={paint + '-hint'} disabled={disabled} onClick={() => onBegin(mode)}>
        <svg className="evalc-action__art" viewBox="0 0 88 80" fill="none" aria-hidden="true"
          strokeLinecap="round" strokeLinejoin="round">
          <defs>
            <linearGradient id={paint} x1=".2" y1="0" x2=".68" y2="1">
              <stop stopColor="var(--glint)"/>
              <stop offset=".6" stopColor="var(--pigment)"/>
              <stop offset="1" stopColor="var(--shade)"/>
            </linearGradient>
          </defs>
          <ellipse cx="44" cy="70" rx="29" ry="4" fill="var(--shade)" opacity=".12"/>
          <Art fill={'url(#' + paint + ')'}/>
        </svg>
        <span className="evalc-action__copy">
          <strong>{label}</strong>
          <span id={paint + '-hint'}>{hint}</span>
        </span>
        <ArrowUpRight className="evalc-action__arrow" aria-hidden="true"/>
      </button>;
    })}
  </section>;
}

type Paint = { fill: string };

function SampleFlask({ fill }: Paint) {
  return <>
    <path d="M15 27v9m-4-4.5h8M70 40v6m-3-3h6" stroke="#50bdba" strokeWidth="2"/>
    <path d="M34 19v15L16 59a7 7 0 0 0 6 11h44a7 7 0 0 0 6-11L54 34V19"
      fill="#f9ffff" stroke="#257478" strokeWidth="2.4"/>
    <path d="M37 22v13L20 60q-4 7 4 7h40q8 0 4-7L51 35V22" fill="#c5f7f3"/>
    <path d="M31 45q7-4 14 0t14 0l11 16q3 7-5 7H23q-8 0-5-7Z" fill={fill}/>
    <path d="M32 45q7-4 13 0t13 0" stroke="#fbffff" strokeWidth="2"/>
    <path d="M40 25v11l-6 8m-4 6-7 11" stroke="white" strokeWidth="3.4"/>
    <path d="M60 52h-5m8 5h-4m7 5h-7" stroke="#126765" strokeWidth="1.8"/>
    <rect x="30" y="14" width="28" height="8" rx="3.5" fill="#83ebe1" stroke="#226d71" strokeWidth="2"/>
    <path d="M34 17h13" stroke="white" strokeWidth="2"/>
    <g className="ev-flask-bubbles">
      <circle cx="39" cy="56" r="3.5" fill="white" opacity=".9"/>
      <circle cx="47" cy="50" r="2" fill="white"/>
      <circle cx="45" cy="35" r="2.5" fill="#40cbbc"/>
      <circle cx="43" cy="8" r="3" fill="var(--pigment)"/>
      <circle cx="54" cy="5" r="2" fill="#7adae0"/>
    </g>
    <path d="M66 12q1 9 8 10-7 1-8 10-1-9-8-10 7-1 8-10Z" fill="#ffc354"/>
  </>;
}

function CaseSheet({ fill }: Paint) {
  return <>
    <g transform="rotate(-7 37 41)">
      <rect x="13" y="14" width="47" height="55" rx="7" fill={fill} stroke="#365ba1" strokeWidth="2"/>
      <rect x="17" y="10" width="47" height="55" rx="6" fill="#fff" stroke="#365ba1" strokeWidth="2"/>
      <rect x="30" y="7" width="21" height="9" rx="3" fill={fill} stroke="#365ba1" strokeWidth="1.6"/>
      <path d="M34 10h10" stroke="#d9f1ff" strokeWidth="1.8"/>
      <path d="M37 27h18M37 38h14M37 49h8" stroke="#b5ccef" strokeWidth="3"/>
      <g className="ev-sheet-checks" stroke="#4076de" strokeWidth="2.8">
        <path pathLength="1" d="m24 26 3 3 5-6"/>
        <path pathLength="1" d="m24 37 3 3 5-6"/>
        <path pathLength="1" d="m24 48 3 3 5-6"/>
      </g>
    </g>
    <g className="ev-sheet-pencil">
      <g transform="rotate(34 61 48)" stroke="#8a541e" strokeWidth="1.8">
        <path d="M55 34V26a6 6 0 0 1 12 0v8" fill="#ff9988"/>
        <path d="M55 32h12v30l-6 9-6-9Z" fill="#ffbb40"/>
        <path d="M58 35v22" stroke="#fff0ac" strokeWidth="3"/>
        <path d="m55 61 6 10 6-10q-6-4-12 0Z" fill="#ffebc7"/>
        <path d="m59 68 2 3 2-3" fill="#754624"/>
        <path d="M55 29h12" stroke="white" strokeWidth="3"/>
      </g>
    </g>
  </>;
}

function ImportTray({ fill }: Paint) {
  return <>
    <path d="m12 50 9-17h46l9 17-6 12H18Z" fill="#f6c387" stroke="#b56124" strokeWidth="2"/>
    <path d="M18 50h52l-5-12H23Z" fill="#a95628"/>
    <g className="ev-import-file">
      <path d="M24 54V14q0-5 5-5h23l12 12v33Z" fill="white" stroke="#b86222" strokeWidth="2"/>
      <path d="M52 9v9q0 3 3 3h9" fill="#ffe4aa" stroke="#b86222" strokeWidth="2"/>
      <path d="m37 24-6 5 6 5m14-10 6 5-6 5m-5-12-4 14" stroke="#eb842d" strokeWidth="3"/>
      <path d="M32 41h24m-24 5h14" stroke="#ffdc9a" strokeWidth="2.5"/>
    </g>
    <path d="M12 49h18l5 7h18l5-7h18l-3 16q-1 5-6 5H21q-5 0-6-5Z" fill={fill} stroke="#ad571b" strokeWidth="2.2"/>
    <path d="M16 52h12l5 7h21l5-7h13" stroke="#ffecaf" strokeWidth="2"/>
    <rect x="36" y="62" width="16" height="3" rx="1.5" fill="#ac511d"/>
    <path d="M12 20v14m-5-5 5 5 5-5M75 24v12m-4-4 4 4 4-4" stroke="#ea902b" strokeWidth="2.6"/>
  </>;
}

function TraceLens({ fill }: Paint) {
  return <>
    <g stroke="#ac9be9" strokeWidth="3.6">
      <path d="M15 22h14q6 0 6 6v8q0 7 7 7h20M15 22v31q0 6 6 6h9"/>
      <path className="ev-trace-path" pathLength="1" d="M15 22h14q6 0 6 6v8q0 7 7 7h20" stroke="#7555d4"/>
    </g>
    <rect x="8" y="15" width="14" height="14" rx="4" fill={fill} stroke="#574193" strokeWidth="1.8"/>
    <circle cx="30" cy="59" r="5" fill="white" stroke="#8b76dc" strokeWidth="3"/>
    <circle cx="35" cy="40" r="5.5" fill="#a893f3" stroke="#574193" strokeWidth="1.5"/>
    <g className="ev-trace-lens">
      <path d="m62 49 14 15" stroke="#4e397b" strokeWidth="12"/>
      <path d="m62 49 14 15" stroke="#9978ea" strokeWidth="8"/>
      <path d="m64 48 12 13" stroke="#d9caff" strokeWidth="2.5"/>
      <circle cx="53" cy="34" r="22" fill={fill} stroke="#51378c" strokeWidth="2.2"/>
      <circle cx="53" cy="34" r="16.5" fill="#fbfaff" stroke="#6143aa" strokeWidth="1.6"/>
      <path d="M34 32a19 19 0 0 1 16-17" stroke="#efe4ff" strokeWidth="2.5"/>
      <path d="m42 36 5-1 4-8 5 14 4-8h4" stroke="#7555d4" strokeWidth="3"/>
    </g>
  </>;
}
