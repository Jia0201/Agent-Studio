import type {
  Adapter,
  Operation,
  Protocol,
} from '@agent-studio/contracts/legacy/index';

export type CatalogRoute = {
  id: string;
  operations: string[];
  runtimeStatus: 'implemented-unverified' | 'needs-adapter';
};

export type CatalogProvider = {
  id: string;
  name: string;
  region: 'cn' | 'global';
  connectionFields?: Array<{
    id: 'apiKey' | 'workspaceId';
    label: string;
    kind: 'secret' | 'text';
    required: boolean;
    placeholder?: string;
  }>;
  connectionProfiles?: Array<{
    id: string;
    name: string;
    requiredInputs: Array<'apiKey' | 'workspaceId'>;
    notes: string;
  }>;
  routes: CatalogRoute[];
  models: Array<{
    id: string;
    displayName: string;
    recommended: boolean;
    routeIds: string[];
  }>;
};

export type Catalog = {
  revision: string;
  providers: CatalogProvider[];
};

export const PROTOCOLS: { id: Protocol; name: string; url: string }[] = [
  { id: 'openai', name: 'OpenAI 兼容', url: 'https://api.openai.com/v1' },
  { id: 'anthropic', name: 'Anthropic', url: 'https://api.anthropic.com/v1' },
  {
    id: 'gemini',
    name: 'Google Gemini',
    url: 'https://generativelanguage.googleapis.com/v1beta',
  },
  { id: 'cohere', name: 'Cohere', url: 'https://api.cohere.com/v2' },
  {
    id: 'jev',
    name: 'Jev 结构化决策 (TypeSafe AI)',
    url: 'https://api.typesafe.ai/v1',
  },
  {
    id: 'mock',
    name: '本地 Mock（协议与异常测试）',
    url: 'http://127.0.0.1:4319/v1',
  },
];

export const PROTOCOL_LABELS: Record<Protocol, string> = {
  openai: 'OpenAI 兼容',
  anthropic: 'Anthropic',
  gemini: 'Google Gemini',
  cohere: 'Cohere',
  jev: 'Jev 结构化决策',
  mock: '本地 Mock',
};

export const ADAPTERS: { id: Adapter; name: string }[] = [
  { id: 'openai-responses', name: 'OpenAI Responses 协议' },
  { id: 'openai', name: 'OpenAI Chat Completions 兼容协议' },
  { id: 'anthropic', name: 'Anthropic 原生协议' },
  { id: 'gemini', name: 'Gemini 原生协议' },
  { id: 'cohere', name: 'Cohere Rerank 协议' },
  { id: 'jev', name: 'Jev 结构化决策协议 (/systemone)' },
  { id: 'dashscope-image', name: '百炼 / DashScope 原生图像' },
  { id: 'dashscope-video', name: '百炼 / DashScope 原生视频' },
  { id: 'mock', name: '本地 Mock 协议' },
];

export const ADAPTER_PATHS: Partial<
  Record<Adapter, Partial<Record<Operation, string>>>
> = {
  'openai-responses': { chat: '/responses' },
  anthropic: { chat: '/messages' },
  openai: {
    chat: '/chat/completions',
    image: '/images/generations',
    'image-edit': '/images/edits',
    video: '/videos',
  },
  'dashscope-image': {
    image: '/api/v1/services/aigc/image-generation/generation',
    'image-edit': '/api/v1/services/aigc/image-generation/generation',
  },
  'dashscope-video': {
    video: '/api/v1/services/aigc/video-generation/video-synthesis',
  },
  jev: {
    decision: '/systemone',
  },
};

export function hostLabel(url?: string): string {
  if (!url) return '';
  try {
    return new URL(url).host;
  } catch {
    return url;
  }
}

export function catalogModelOperations(
  provider: CatalogProvider,
  routeIds: string[]
): string[] {
  const ops = new Set<string>();
  for (const routeId of routeIds) {
    const route = provider.routes.find(
      (item) =>
        item.id === routeId && item.runtimeStatus === 'implemented-unverified'
    );
    if (!route) continue;
    for (const op of route.operations) ops.add(op);
  }
  return [...ops];
}

export function catalogSelectableModels(provider: CatalogProvider) {
  return provider.models
    .filter((model) => model.recommended)
    .map((model) => ({
      ...model,
      operations: catalogModelOperations(provider, model.routeIds),
    }))
    .filter((model) => model.operations.length > 0);
}
