import type { StudioPage } from '../types';

export const settingsNavPages: StudioPage[] = [
  {
    id: 'P23',
    label: '租户与空间',
    group: '观测与管理',
    href: '/spaces',
    navigation: true,
  },
  {
    id: 'P28',
    label: '系统设置',
    group: '观测与管理',
    href: '/settings',
    navigation: true,
  },
];
