import type { AgentView, DataState, RunStatus } from '@/features/agents/types';

export type AgentPageStateRule = {
  state: DataState;
  title: string;
  description: string;
  preservesInput: boolean;
  allowsRetry: boolean;
};

const commonStates: AgentPageStateRule[] = [
  { state: 'loading', title: '正在加载', description: '等待服务端返回当前账户可访问的数据。', preservesInput: true, allowsRetry: false },
  { state: 'empty', title: '暂无数据', description: '服务端没有返回可展示的记录。', preservesInput: true, allowsRetry: false },
  { state: 'error', title: '加载失败', description: '展示脱敏错误，并允许重新请求安全的读取操作。', preservesInput: true, allowsRetry: true },
  { state: 'conflict', title: '版本冲突', description: '保留本地输入，比较服务端 revision 后再决定如何处理。', preservesInput: true, allowsRetry: false },
  { state: 'stale', title: '数据已更新', description: '当前投影不是最新版本，需要刷新后再执行写操作。', preservesInput: true, allowsRetry: true },
  { state: 'unavailable', title: '能力暂不可用', description: '明确展示未实现、未验证或权限不足的原因。', preservesInput: true, allowsRetry: false },
];

export const agentPageStateMatrix: Record<AgentView, AgentPageStateRule[]> = {
  applications: commonStates,
  create: commonStates.filter(item => item.state !== 'empty'),
  external: commonStates.filter(item => item.state !== 'empty'),
  preview: commonStates,
  orchestration: commonStates,
  member: commonStates,
  conversation: commonStates,
  'mobile-preview': commonStates,
  trace: commonStates,
  context: commonStates,
  memory: commonStates,
  skills: commonStates,
  mcp: commonStates,
  tests: commonStates,
  releases: commonStates,
  settings: commonStates.filter(item => item.state !== 'empty'),
};

export const runStatusPresentation: Record<RunStatus, { label: string; tone: 'neutral' | 'active' | 'success' | 'danger' | 'warning'; terminal: boolean }> = {
  queued: { label: '排队中', tone: 'neutral', terminal: false },
  dispatching: { label: '连接执行器', tone: 'active', terminal: false },
  running: { label: '运行中', tone: 'active', terminal: false },
  waiting_input: { label: '等待输入', tone: 'warning', terminal: false },
  waiting_tool_confirmation: { label: '等待工具确认', tone: 'warning', terminal: false },
  cancel_requested: { label: '取消中', tone: 'warning', terminal: false },
  succeeded: { label: '已完成', tone: 'success', terminal: true },
  failed: { label: '失败', tone: 'danger', terminal: true },
  cancelled: { label: '已取消', tone: 'neutral', terminal: true },
  timed_out: { label: '已超时', tone: 'danger', terminal: true },
  unknown: { label: '结果未知', tone: 'warning', terminal: true },
};

export const completenessLabels = {
  complete: '完整',
  partial: '部分采集',
  redacted: '已脱敏',
  not_captured: '未采集',
} as const;
