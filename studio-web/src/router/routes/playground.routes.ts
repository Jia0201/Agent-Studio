import type { Route, StudioPage } from '../types';

export const playgroundNavPages: StudioPage[] = [
  {
    id: 'P03',
    label: '模型广场',
    group: '体验',
    href: '/playground/chat',
    route: 'chat',
    navigation: true,
  },
];

const playgroundModalities: ReadonlyArray<readonly [Route, string]> = [
  ['text', '视觉实验'],
  ['image', '图像实验'],
  ['audio', '音频实验'],
  ['video', '视频实验'],
  ['decision', '决策 JEV'],
  ['vector', '向量实验'],
];

export const playgroundExtraRoutes: StudioPage[] = playgroundModalities.map(
  ([route, label]) => ({
    id: 'P03',
    label,
    group: '体验',
    href: `/playground/${route}`,
    route,
  })
);
