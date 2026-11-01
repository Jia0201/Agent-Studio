import { describe, expect, it } from 'vitest';
import { orchestrationLayout } from '../../apps/web/src/features/agents/orchestrationLayout';
import type { AgentMemberSummary } from '../../apps/web/src/features/agents/types';

const members: AgentMemberSummary[] = ['main', 'service', 'ticket', 'product'].map((key, i) => ({ key, name: key, role: i ? 'worker' : 'coordinator', skillCount: 0, mcpCount: 0 }));
describe('P05 配置关系布局', () => {
  it('只连接显式允许的委派，未授权成员仍可见', () => {
    const layout = orchestrationLayout([{ ...members[0], allowTargets: ['service', 'ticket'] }, ...members.slice(1)], 'supervisor');
    expect(layout.nodes).toHaveLength(4);
    expect(layout.edges.map(({ source, target }) => [source, target])).toEqual([['main', 'service'], ['main', 'ticket']]);
    expect(layout.nodes[0].y).toBeLessThan(layout.nodes[1].y);
    expect(layout.nodes[1].y).toBe(layout.nodes[3].y);
  });
  it('没有授权不自动补连线，也不补不存在的成员', () => {
    expect(orchestrationLayout(members, 'supervisor').edges).toEqual([]);
    expect(orchestrationLayout([{ ...members[0], allowTargets: ['missing'] }, ...members.slice(1)], 'supervisor').edges).toEqual([]);
  });
  it('顺序模式保留成员顺序，单成员没有关系边', () => {
    expect(orchestrationLayout(members, 'sequential').edges.map(({ source, target }) => [source, target])).toEqual([['main', 'service'], ['service', 'ticket'], ['ticket', 'product']]);
    expect(orchestrationLayout(members.slice(0, 1), 'single').edges).toEqual([]);
  });
  it('并行模式连接到最后的汇总成员，不伪造成串行委派', () => {
    const layout = orchestrationLayout(members, 'parallel');
    expect(layout.edges.map(({ source, target }) => [source, target])).toEqual([['main', 'product'], ['service', 'product'], ['ticket', 'product']]);
    expect(layout.nodes[0].y).toBe(layout.nodes[2].y);
    expect(layout.nodes[3].y).toBeGreaterThan(layout.nodes[0].y);
  });
  it('32 个成员分行，不丢成员，节点均在画布内且不重叠', () => {
    const large = Array.from({ length: 32 }, (_, i) => ({ ...members[0], key: `member${i}` }));
    large[0].allowTargets = large.slice(1).map(member => member.key);
    const layout = orchestrationLayout(large, 'supervisor');
    expect(layout.nodes).toHaveLength(32); expect(layout.edges).toHaveLength(31);
    for (const [i, node] of layout.nodes.entries()) {
      expect(node.x).toBeGreaterThanOrEqual(0); expect(node.x + layout.nodeWidth).toBeLessThanOrEqual(layout.width);
      expect(node.y + layout.nodeHeight).toBeLessThanOrEqual(layout.height);
      for (const other of layout.nodes.slice(i + 1)) expect(Math.abs(node.x - other.x) >= layout.nodeWidth || Math.abs(node.y - other.y) >= layout.nodeHeight).toBe(true);
    }
  });
});
