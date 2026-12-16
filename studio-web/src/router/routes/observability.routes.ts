import type { StudioPage } from '../types';

export const observabilityNavPages: StudioPage[] = [
  {
    id: 'P20',
    label: '观测中心',
    group: '观测与管理',
    href: '/observability',
    navigation: true,
  },
  {
    id: 'evaluations',
    label: '评测中心',
    group: '观测与管理',
    href: '/evaluations',
    navigation: true,
  },
];

export const observabilityExtraRoutes: StudioPage[] = [
  {
    id: 'P20',
    label: 'Debug',
    group: '观测与管理',
    href: '/observability/debug',
    route: 'debug',
  },
  {
    id: 'P08',
    label: '执行链路',
    group: '观测与管理',
    href: '/observability/agents/trace',
    route: 'agent',
    agentView: 'trace',
    parent: 'P20',
  },
  {
    id: 'P09',
    label: '上下文检查',
    group: '观测与管理',
    href: '/observability/agents/context',
    route: 'agent',
    agentView: 'context',
    parent: 'P20',
  },
  {
    id: 'P20',
    label: '历史记录',
    group: '观测与管理',
    href: '/observability/history',
    route: 'history',
  },
  {
    id: 'P20',
    label: '用量统计',
    group: '观测与管理',
    href: '/observability/usage',
    route: 'usage',
  },
];
