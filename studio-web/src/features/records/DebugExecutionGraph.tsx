import { useEffect, useRef } from 'react';
import { Bot, CornerDownLeft, MessageSquare } from 'lucide-react';
import type { TraceNode } from '@/entries/java/evidence';
import { debugDuration, type DebugGraph } from './debugPresentation';
import { agentName, cycleCount, resultState, stagesFor, type SelectStep } from './debugStages';
import './debug-flow.css';

type Hop = { node: TraceNode; title: string; meta?: string; stage?: string; from?: number; depth: number };

// Each edge starts at the agent that made the delegation, even for nested or parallel calls.
function handoffs(graph: DebugGraph) {
  const {root, final} = graph;
  const hops: Hop[] = [{node:root, title:'主智能体', depth:0}];
  const seen = new Set([root.id]);
  function visit(owner: TraceNode, at: number, depth: number) {
    let current = at;
    for (const step of stagesFor(graph,owner)) {
      const child = step.child;
      if (!child || seen.has(child.id)) continue;
      seen.add(child.id);
      const state = resultState(child);
      const count = cycleCount(stagesFor(graph,child));
      const meta = [state !== '已返回' ? state : count?.includes('ReAct') ? count : undefined, debugDuration(child)];
      hops.push({node:child, title:agentName(child), meta:meta.filter(Boolean).join(' · '), from:current, depth:depth+1});
      const tail = visit(child,hops.length-1,depth+1);
      const next = graph.returns.get(child.id);
      if (next) {
        hops.push({node:owner, title:owner === root ? '交回主智能体' : '交回' + agentName(owner),
          stage:next.node.id, from:tail, depth});
        current = hops.length - 1;
      }
    }
    return current;
  }
  const tail = visit(root,0,0);
  if (final) hops.push({node:final,title:'最终回复',from:tail,depth:0});
  return hops;
}

const pitch = 204, width = 152, height = 56, lane = 68;
function Edge({from, to, hops}: {from:number; to:number; hops:Hop[]}) {
  const x = from*pitch + width, y = hops[from].depth*lane + height/2;
  const end = to*pitch - 4, row = hops[to].depth*lane + height/2;
  return <path className="od-edge" d={`M${x} ${y} C${x+28} ${y} ${end-28} ${row} ${end} ${row} m-6 -4 l6 4 -6 4`}/>;
}

export function DebugExecutionGraph({graph, selected, stage, onSelect}: {
  graph: DebugGraph; selected: TraceNode; stage?: string; onSelect: SelectStep;
}) {
  const path = useRef<HTMLDivElement>(null);
  const hops = handoffs(graph);
  const targetStep = stage && hops.some(h => h.node === selected && h.stage === stage) ? stage : undefined;
  const active = hops.findIndex(hop => hop.node === selected && hop.stage === targetStep);
  useEffect(() => {
    const row = path.current, button = row?.querySelector<HTMLElement>('[aria-pressed=true]');
    if (!row || !button) return;
    const bounds = row.getBoundingClientRect(), selectedBounds = button.getBoundingClientRect();
    if (selectedBounds.right > bounds.right || selectedBounds.left < bounds.left)
      row.scrollLeft += selectedBounds.left - bounds.left - (bounds.width - selectedBounds.width) / 2;
  }, [active,graph]);
  return <div ref={path} className="od-graph-scroll" role="group" aria-label="智能体交接">
    <div className="od-graph" style={{width:(hops.length-1)*pitch+width, height:height+lane*Math.max(...hops.map(h=>h.depth))}}>
      <svg className="od-edges" aria-hidden="true">
        {hops.map(({from},i) => from !== undefined && <Edge key={i} from={from} to={i} hops={hops}/>)}
      </svg>
      {hops.map(({node,stage:target,title,meta,depth},i) => {
        const Icon = target ? CornerDownLeft : node === graph.final ? MessageSquare : Bot;
        return <button key={node.id + '/' + (target ?? '')} type="button" className="od-graph-node"
          style={{left:i*pitch, top:depth*lane, width, height}} data-kind={node.kind} title={title}
          aria-pressed={active === i} onClick={() => onSelect(node.id,target)}>
          <span className="od-node-icon"><Icon size={16} aria-hidden="true"/></span>
          <span className="od-node-text"><strong>{title}</strong>{meta && <small>{meta}</small>}</span>
        </button>;
      })}
    </div>
  </div>;
}
