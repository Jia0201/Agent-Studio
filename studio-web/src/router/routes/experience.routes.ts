import type { StudioPage } from '../types';

export const experienceTopNavPages: StudioPage[] = [
  {
    id: 'P17',
    label: '智能体验',
    group: '体验',
    href: '/experience',
    navigation: true,
  },
];

export const experienceBuildNavPages: StudioPage[] = [
  {
    id: 'P26',
    label: '模板中心',
    group: '建设',
    href: '/templates',
    navigation: true,
  },
  {
    id: 'P18',
    label: 'AI 对话首页',
    group: '建设',
    href: '/mobile-home',
    navigation: true,
  },
  {
    id: 'P25',
    label: '卡片配置',
    group: '建设',
    href: '/cards',
    navigation: true,
  },
];

export const experienceDetailPages: StudioPage[] = [
  {
    id: 'P27',
    label: '结果卡片编辑',
    group: '建设',
    href: '/cards/edit',
    parent: 'P25',
  },
];
