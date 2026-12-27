import type { ObservationTab, StudioPage } from '../types';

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

export const evaluationPages: StudioPage[] = [
  {id:'evaluation-datasets',label:'评测集',group:'观测与管理',href:'/evaluations/datasets',parent:'evaluations'},
  {id:'evaluation-templates',label:'模板与评分器',group:'观测与管理',href:'/evaluations/templates',parent:'evaluations'},
];

export const observationDestinations: Record<ObservationTab, StudioPage> = {
  telemetry: {id:'P20', label:'链路观测', group:'观测与管理', href:'/observability'},
  debug: {id:'observation-debug', label:'Debug', group:'观测与管理', href:'/observability/debug', parent:'P20'},
  models: {id:'observation-models', label:'模型记录', group:'观测与管理', href:'/observability/history', parent:'P20'},
  usage: {id:'observation-usage', label:'模型统计', group:'观测与管理', href:'/observability/usage', parent:'P20'},
};
export const observationPages = Object.values(observationDestinations).filter(item => item.parent === 'P20');

export const observabilityExtraRoutes: StudioPage[] = [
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
];
