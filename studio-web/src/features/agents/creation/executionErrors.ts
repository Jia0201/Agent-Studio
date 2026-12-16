import { ApiError, errorText } from '@/shared/api/client';

const reasons: Record<string, string> = {
  INVALID_SCRIPT_MODE: '无法识别脚本权限，请重新选择。',
  PYTHON_NOT_AUTHORIZED: '当前配置未获 Python 脚本授权，请刷新页面并核对权限。',
  KNOWLEDGE_ENTRY_MEMBER_ONLY: '仅入口智能体可以挂载知识库，请检查负责人和挂载配置。',
  KNOWLEDGE_UNAVAILABLE: '知识库服务暂不可用，请稍后重试。',
  KNOWLEDGE_BASE_NOT_FOUND: '知识库已删除或不可用，请在知识库标签页检查挂载。',
  KNOWLEDGE_VERSION_CONFLICT: '知识库版本已变化，请核对后重新挂载。',
  KNOWLEDGE_SCOPE_DENIED: '当前会话无法访问知识库，请确认权限和挂载后新建会话。',
  KNOWLEDGE_VERIFIED_MEMBER_REQUIRED: '含知识库的智能体仅供已验证的租户成员使用。',
  KNOWLEDGE_MESSAGE_TOO_LONG: '问题过长，请精简后再试。',
  KNOWLEDGE_BUSY: '知识库正在处理其他请求，请稍后重试。',
  SANDBOX_UNSUPPORTED_TEAM: '隔离模式暂不支持固定团队，请使用单个 Agent。',
  SANDBOX_UNSUPPORTED_MEMORY: '隔离模式暂不支持长期记忆，请移除记忆绑定和记忆写入设置。',
  SANDBOX_UNSUPPORTED_EXECUTION_STRATEGY: '隔离模式暂不支持计划模式、团队协作或整次执行预算。',
  SANDBOX_UNSUPPORTED_MODEL_OR_BUDGET: '请使用固定模型版本，并将最大轮次设为 1 至 32。',
  SANDBOX_UNSUPPORTED_TEAM_OR_MEMORY: '隔离模式暂不支持团队协作或长期记忆。',
  SANDBOX_UNSUPPORTED_TOOL_POLICY: '当前工具授权无法在隔离环境执行，请检查工具白名单和绑定版本。',
  SANDBOX_SCRIPT_DISABLED: '当前隔离环境未启用获批脚本执行。',
  SANDBOX_SESSION_MODE_MISMATCH: '会话与当前隔离模式不匹配，请新建会话。',
  SANDBOX_UNAVAILABLE: '隔离节点不可用，本次请求已停止。',
  INVALID_AGENT_RUNTIME: '请选择受支持的应用执行底座。',
  FIXED_TEAM_REQUIRES_AGENTSCOPE: '多智能体协作需要 AgentScope，请调整执行底座。',
  EXECUTION_STRATEGY_REQUIRES_AGENTSCOPE: '当前执行设置需要 AgentScope，请调整执行底座。',
  MEMORY_REQUIRES_AGENTSCOPE: '使用记忆需要 AgentScope，请调整执行底座。',
  MODEL_PROTOCOL_REQUIRES_AGENTSCOPE: '当前模型连接协议需要 AgentScope，请调整执行底座或选择标准 Chat Completions 连接。',
  AGENT_RUNTIME_UNAVAILABLE: '所选底座暂不可用，请检查运行网关或更换底座。',
  AGENT_RUNTIME_MISMATCH: '运行服务返回的底座与应用配置不一致，请核对运行环境。',
  PUBLICATION_REQUIRES_AGENTSCOPE: '当前发布渠道仅支持 AgentScope。',
  INVALID_EXECUTION_SETTINGS: '请检查执行策略、团队成员和资源配置。',
  INVALID_TEAM_LEADER: '请从团队成员中重新选择负责人。',
  DUPLICATE_MEMBER_NAME: '团队成员名称重复，请修改后再保存。',
  INVALID_TEAM_MODE: '协作方式与当前成员编排不匹配。',
  STRATEGY_MEMBERS_MISMATCH: 'AI Teams 至少需要添加一名成员。请检查协作方式与成员列表。',
  STRATEGY_LIMITS_MISMATCH: '入口成员的运行限制与应用设置不一致，请重新设置轮次和超时。',
  EXECUTION_LIMIT_UNSUPPORTED: '入口成员最多执行 32 轮，超时上限为 300 秒。',
  CONFLICTING_RESOURCE_BINDINGS: '检测到不同的资源绑定，请重新核对草稿。',
  EXECUTION_STRATEGY_RUNTIME_NOT_ENABLED: '当前执行服务未启用所选执行策略，请联系管理员。系统不会自动切换策略。',
  FIXED_TEAM_MEMORY_NOT_ENABLED: '当前团队执行服务不支持绑定记忆。请检查成员配置。',
  FIXED_TEAM_RUNTIME_NOT_ENABLED: '当前执行服务未启用多成员协作，请联系管理员。',
  TEAM_DELEGATION_REQUIRED: '请在负责人的「委派授权」中勾选可调用的成员，并保存配置。',
};

const parameterLabels: Record<string, string> = {
  TEMPERATURE: '温度', TOP_P: 'Top P', TOP_K: 'Top K', MAX_TOKENS: '最大输出 Token',
  THINKING_MODE: '思考模式', REASONING_EFFORT: '思考强度', TOOLS: '工具定义',
};
const parameterErrors: Record<string, string> = {
  PARAMETER_UNSUPPORTED: '当前模型不支持此参数',
  PARAMETER_DISABLED: '此参数尚未开放',
  PARAMETER_RANGE: '参数值超出模型允许的范围',
  PARAMETER_STEP: '参数值不符合模型允许的步长',
  PARAMETER_TYPE: '参数类型与模型要求不符',
  INVALID_PARAMETER_MODE: '参数模式无效',
  INVALID_PARAMETER_VALUE: '参数值无效',
  MEMBER_SYSTEM_PROMPT_ONLY: '请在「Agent 配置」中填写系统提示词',
};

export function parameterIssue(error: unknown) {
  if (!(error instanceof ApiError)) return;
  const code = error.code ?? error.message;
  const unavailable = /^AGENT_PARAMETER_NOT_MIGRATED_([A-Z_]+)$/.exec(code);
  if (!unavailable && !Object.hasOwn(parameterErrors, code)) return;
  const index = error.details?.memberIndex;
  const field = error.details?.parameterLabel;
  const label = typeof field === 'string' && Object.values(parameterLabels).includes(field)
    ? field : parameterLabels[unavailable?.[1] ?? ''] ?? '模型参数';
  return {
    memberIndex: typeof index === 'number' && Number.isInteger(index) && index >= 0 ? index : undefined,
    label,
    reason: unavailable ? '当前执行服务暂不支持此参数' : parameterErrors[code],
    prompt: code === 'MEMBER_SYSTEM_PROMPT_ONLY',
  };
}

export function executionErrorText(error: unknown): string {
  const issue = parameterIssue(error);
  if (issue) return issue.prompt ? issue.reason : `「${issue.label}」设置无效，${issue.reason}。请检查模型默认设置或切换模型。`;
  if (error instanceof ApiError) {
    const code = error.code ?? error.message;
    if (Object.hasOwn(reasons, code)) return reasons[code];
  }
  return errorText(error);
}
