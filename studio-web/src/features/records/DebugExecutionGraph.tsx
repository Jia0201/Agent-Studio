import { useId } from 'react';
import { Bot, Cpu, GitBranch, MessageSquare, Wrench } from 'lucide-react';
import type { TraceNode } from '@/entries/java/evidence';
import { debugDuration, debugModel, type DebugGraph } from './debugPresentation';

const icons = { agent: Bot, model: Cpu, tool: Wrench, output: MessageSquare };
const kinds = { agent: '智能体', model: '模型', tool: '工具', output: '回复' };
const width = 164;
const height = 56;
const columnGap = 54;
const rowGap = 16;
const inset = 20;

export function DebugExecutionGraph({
  graph, selected, onSelect,
}: {
  graph: DebugGraph;
  selected: string;
  onSelect: (key: string) => void;
}) {
  const arrowId = useId();
  const maxRows = Math.max(1, ...graph.columns.map(column => column.length));
  const innerHeight = maxRows * (height + rowGap) - rowGap;
  const points = new Map<string, { x: number; y: number }>();

  graph.columns.forEach((column, level) => {
    const offset = (innerHeight - (column.length * (height + rowGap) - rowGap)) / 2;
    column.forEach((node, row) => points.set(node.id, {
      x: inset + level * (width + columnGap),
      y: inset + offset + row * (height + rowGap),
    }));
  });

  return (
    <div className="od-graph-scroll" role="region" aria-label="可滚动的链路执行图" tabIndex={0}>
      <div className="od-graph" style={{
        width: inset * 2 + graph.columns.length * (width + columnGap) - columnGap,
        height: inset * 2 + innerHeight,
      }}>
        <svg className="od-graph__edges" aria-hidden="true" width="100%" height="100%">
          <defs>
            <marker id={arrowId} viewBox="0 0 8 8" refX="7" refY="4" markerWidth="7" markerHeight="7" orient="auto">
              <path d="M1 1 L7 4 L1 7" fill="none" stroke="context-stroke" />
            </marker>
          </defs>
          {graph.edges.map(({ from, to }) => {
            const source = points.get(from), target = points.get(to);
            if (!source || !target || target.x <= source.x) return null;
            const x1 = source.x + width, x2 = target.x - 3, mid = (x1 + x2) / 2;
            const y1 = source.y + height / 2, y2 = target.y + height / 2;
            return <path key={from + '>' + to} d={`M ${x1} ${y1} C ${mid} ${y1}, ${mid} ${y2}, ${x2} ${y2}`}
              className={selected === from || selected === to ? 'od-edge od-edge--active' : 'od-edge'}
              markerEnd={`url(#${arrowId})`} />;
          })}
        </svg>
        {graph.nodes.map(node => {
          const point = points.get(node.id);
          if (!point) return null;
          const kind = node.kind as keyof typeof icons;
          const Icon = icons[kind] ?? GitBranch;
          const duration = debugDuration(node);
          return <button
            key={node.id}
            type="button"
            className="od-graph-node"
            data-kind={node.kind}
            aria-pressed={selected === node.id}
            title={node.label}
            onClick={() => onSelect(node.id)}
            style={{ left: point.x, top: point.y, width, height }}
          >
            <span className="od-node-icon"><Icon size={16} aria-hidden="true" /></span>
            <span className="od-node-text">
              <strong>{kind === 'model' ? debugModel(node) ?? node.label : node.label}</strong>
              <small>{graph.root.id === node.id ? '入口' : kinds[kind] ?? '执行记录'}
                {duration ? ' · ' + duration : ''}</small>
            </span>
          </button>;
        })}
      </div>
    </div>
  );
}
