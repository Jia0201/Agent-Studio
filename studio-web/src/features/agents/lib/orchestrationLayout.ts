import type { AgentMemberSummary } from '@/features/agents/types';

export type TeamTemplate = 'single' | 'sequential' | 'parallel' | 'supervisor';
export const teamTemplateLabels: Record<TeamTemplate, string> = { single: '单 Agent', sequential: '顺序执行', parallel: '并行汇总', supervisor: '主从协作' };
const nodeWidth = 276, nodeHeight = 136, gapX = 32, gapY = 76, padding = 28;

// This is a configuration diagram, never a projection of actual runtime calls.
export function orchestrationLayout(members: AgentMemberSummary[], template: TeamTemplate) {
  const rows: AgentMemberSummary[][] = [];
  const chunk = (items: AgentMemberSummary[]) => { for (let i = 0; i < items.length; i += 4) rows.push(items.slice(i, i + 4)); };
  if (template === 'supervisor') { if (members[0]) rows.push([members[0]]); chunk(members.slice(1)); }
  else if (template === 'parallel') { chunk(members.slice(0, -1)); if (members.length) rows.push([members[members.length - 1]]); }
  else members.forEach(member => rows.push([member]));
  const columns = Math.max(1, ...rows.map(row => row.length));
  const width = columns * nodeWidth + (columns - 1) * gapX + padding * 2;
  const height = Math.max(1, rows.length) * (nodeHeight + gapY) - gapY + padding * 2;
  const nodes = rows.flatMap((row, rowIndex) => row.map((member, index) => ({ member, row: rowIndex, x: (width - (row.length * nodeWidth + (row.length - 1) * gapX)) / 2 + index * (nodeWidth + gapX), y: padding + rowIndex * (nodeHeight + gapY) })));
  const pairs: { source: string; target: string }[] = template === 'supervisor'
    ? members.flatMap(member => (member.allowTargets ?? []).map(target => ({ source: member.key, target })))
    : template === 'sequential' ? members.slice(1).map((member, index) => ({ source: members[index].key, target: member.key }))
      : template === 'parallel' ? members.slice(0, -1).map(member => ({ source: member.key, target: members[members.length - 1].key })) : [];
  const edges = pairs.flatMap(pair => {
    const from = nodes.find(node => node.member.key === pair.source), to = nodes.find(node => node.member.key === pair.target);
    if (!from || !to) return [];
    const x1 = from.x + nodeWidth / 2, y1 = from.y + nodeHeight, x2 = to.x + nodeWidth / 2, y2 = to.y;
    // Longer connections travel in the side gutter, not through intervening cards.
    const path = to.row - from.row > 1
      ? `M ${x1} ${y1} V ${y1 + gapY / 2} H 12 V ${y2 - gapY / 2} H ${x2} V ${y2}`
      : `M ${x1} ${y1} V ${(y1 + y2) / 2} H ${x2} V ${y2}`;
    return [{ ...pair, path, x1, y1, x2, y2, label: `${from.member.name} → ${to.member.name}` }];
  });
  return { nodes, edges, width, height, nodeWidth, nodeHeight };
}
