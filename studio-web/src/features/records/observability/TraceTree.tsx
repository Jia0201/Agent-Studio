import { useMemo, useState } from 'react';
import { ChevronDown, ChevronRight } from 'lucide-react';
import type { TimelineRow } from './historicalCalls';

export function orderedTree(spans: TimelineRow[], folded: ReadonlySet<string>) {
  const index = new Map(spans.map(s => [s.span_id, s]));
  const children = new Map<string, TimelineRow[]>();
  const ordered = [...spans].sort((a,b) => a.start_time_ms - b.start_time_ms);
  const roots: TimelineRow[] = [];
  for (const span of ordered) {
    const parent = span.parent_span_id;
    if (!parent || !index.has(parent) || parent === span.span_id) roots.push(span);
    else {
      const group = children.get(parent) ?? [];
      group.push(span);
      children.set(parent, group);
    }
  }
  const rows: {span: TimelineRow; depth: number; expandable: boolean}[] = [];
  const visited = new Set<string>();
  // Walk disconnected components too. A malformed parent cycle must not hide the rest of the trace.
  for (const first of [...roots, ...ordered]) {
    const stack = [{span:first, depth:0, visible:true}];
    while (stack.length) {
      const {span, depth, visible} = stack.pop()!;
      if (visited.has(span.span_id)) continue;
      visited.add(span.span_id);
      const group = children.get(span.span_id) ?? [];
      if (visible) rows.push({span, depth, expandable: group.some(child => !visited.has(child.span_id))});
      for (let i=group.length-1; i>=0; i--) {
        stack.push({span:group[i], depth:depth+1, visible:visible && !folded.has(span.span_id)});
      }
    }
  }
  return rows;
}

export function TraceTree({spans, selected, select}: {
  spans: TimelineRow[];
  selected?: string;
  select: (id:string) => void;
}) {
  const [folded,setFolded] = useState(new Set<string>());
  const rows = useMemo(() => orderedTree(spans, folded), [spans, folded]);
  const start = spans.reduce((min,s) => Math.min(min,s.start_time_ms), Infinity);
  const end = spans.reduce((max,s) => Math.max(max,s.end_time_ms), 0);
  const historical = spans.filter(s => s.origin === 'history').length;
  const total = Math.max(1,end-start);
  const toggle = (id:string) => {
    const next = new Set(folded);
    if (next.has(id)) next.delete(id);
    else {
      next.add(id);
      if (selected && !orderedTree(spans,next).some(row => row.span.span_id === selected)) select(id);
    }
    setFolded(next);
  };
  if (!rows.length) return <div className="obs-empty">暂无 Span 记录</div>;
  return <div className="obs-col-scroll obs-timeline">
    <div className="obs-ruler">
      <span>Span 调用树 · {spans.length-historical}{historical > 0 && ' + ' + historical + ' 条历史执行记录'}</span>
      <div className="obs-ruler__ticks"><span>0ms</span><span>{Math.round(total/2)}ms</span><span>{total}ms</span></div>
      <span className="obs-align-right">耗时</span>
    </div>
    {rows.map(({span,depth,expandable}) => {
      const left = Math.min(99, (span.start_time_ms-start) / total * 100);
      const width = Math.min(100-left,Math.max(1,span.duration_ms / total * 100));
      const open = !folded.has(span.span_id);
      const label = span.name === 'invoke_agent' && !span.parent_span_id ? '主智能体' : span.name;
      return <div key={span.span_id} className={'obs-span-row' + (selected === span.span_id ? ' is-selected' : '')}>
        <div className="obs-span-name" style={{paddingLeft:Math.min(depth,8)*16}}>
          {expandable ? <button type="button" className="ot-fold" aria-expanded={open}
            aria-label={(open ? '折叠' : '展开') + label} onClick={() => toggle(span.span_id)}>
            {open ? <ChevronDown size={14}/> : <ChevronRight size={14}/>}
          </button> : <span className="ot-branch">{depth ? '└' : ''}</span>}
          <span className={'obs-kind obs-kind--' + span.kind}>{span.kind}</span>
          <button type="button" className="ot-span-pick" title={span.name} aria-pressed={selected === span.span_id}
            onClick={() => select(span.span_id)}>{label}</button>
        </div>
        <span className="obs-bar-track">
          <span className={'obs-bar obs-bar--' + (span.status === 'error' ? 'error' : span.kind)}
            style={{left:left+'%',width:width+'%'}}/>
        </span>
        <span className="obs-span-dur">{span.duration_ms.toFixed(0)}ms</span>
      </div>;
    })}
  </div>;
}
