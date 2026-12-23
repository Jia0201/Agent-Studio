import type { StudioPage } from '../types';

export const resourceNavPages: StudioPage[] = [
  {
    id: 'P13',
    label: 'Skills',
    group: '资源',
    href: '/skills',
    route: 'skills',
    agentView: 'skills',
    navigation: true,
  },
  {
    id: 'P15',
    label: 'MCP 管理',
    group: '资源',
    href: '/mcp',
    route: 'mcp',
    agentView: 'mcp',
    navigation: true,
  },
  {
    id: 'tools',
    label: '工具',
    group: '资源',
    href: '/tools',
    navigation: true,
  },
  {
    id: 'prompts',
    label: '提示词模板',
    group: '资源',
    href: '/prompts',
    route: 'prompts',
    navigation: true,
  },
  {
    id: 'P19',
    label: '模型管理',
    group: '资源',
    href: '/models',
    route: 'models',
    navigation: true,
  },
  {
    id: 'P10',
    label: '记忆',
    group: '资源',
    href: '/memory',
    parent: 'P04',
  },
  {
    id: 'P22',
    label: '知识服务',
    group: '资源',
    href: '/knowledge',
    navigation: true,
  },
];

export const resourceDetailPages: StudioPage[] = [
  {
    id: 'P14',
    label: 'Skill 包编辑',
    group: '资源',
    href: '/skills/edit',
    route: 'skills',
    agentView: 'skills',
    parent: 'P13',
  },
  {
    id: 'skill-builder',
    label: '智能创建 Skill',
    group: '资源',
    href: '/skills/builder',
    route: 'skills',
    agentView: 'skill-builder',
    parent: 'P13',
  },
  {
    id: 'P16',
    label: 'MCP 工具',
    group: '资源',
    href: '/mcp/tools',
    route: 'mcp',
    agentView: 'mcp',
    parent: 'P15',
  },
];
