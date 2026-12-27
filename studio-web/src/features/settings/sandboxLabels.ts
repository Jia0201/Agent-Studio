import type { SessionIsolationMode } from '@agent-studio/contracts/legacy/agent/sandbox';

export const sandboxScope = {
  execution: '仅脚本',
  required: '整个会话',
  off: '未启用',
} satisfies Record<SessionIsolationMode, string>;
