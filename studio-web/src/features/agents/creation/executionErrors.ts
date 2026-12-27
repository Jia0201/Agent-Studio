import { displayError, serviceUnavailable } from '@/shared/api/errorMessage';
import { ApiError, errorText } from '@/shared/api/client';

export const nativeServiceErrors = {
  AGENTSCOPE_NATIVE_UNAVAILABLE: '旧版会话服务已停用。请新建会话，使用当前版本继续对话。',
  AGENTSCOPE_NATIVE_FILES_UNSUPPORTED: '旧版会话无法接收附件。请新建会话后重新添加附件。',
  AGENTSCOPE_NATIVE_SCRIPT_UNSUPPORTED: '旧版会话无法运行 Skill 中的脚本。请新建会话后重试。',
  MANAGED_SCRIPT_DEBUG_ONLY: '当前团队会话未启用脚本工具。请在个人调试会话中检查工具权限。',
  SESSION_FILES_DISABLED: '当前会话尚未启用文件服务。请移除附件后发送文字，或联系管理员检查文件服务。',
  SESSION_FILE_REQUIRES_SCRIPT: '此文件类型需要已授权的脚本工具。请检查工具权限，或改用文本、图片或 PDF。',
  PYTHON_DEBUG_SESSION_REQUIRED: '此会话创建时未启用脚本执行。请在工作台个人调试中新建会话并选择权限策略。',
  MANAGED_MEMBER_FORBIDDEN: '当前成员无权使用本轮工具。请在编排中核对入口成员和工具授权。',
  MANAGED_SESSION_FORBIDDEN: '当前会话无权使用这项能力。请检查工作空间和会话归属。',
  MANAGED_GRANT_FORBIDDEN: '本轮工具授权无效。请检查执行记录和工具权限。',
};

const reasons: Record<string, string> = {
  ...nativeServiceErrors,
  DUPLICATE_TOOL_NAME: '同一成员下有重名的工具函数，请检查工具和 MCP 的绑定。',
  TOOL_VERSION_NOT_FOUND: '找不到已绑定的工具版本，请在成员配置中重新选择。',
  CUSTOM_TOOL_GATEWAY_REQUIRED: '当前运行环境未开启工具网关，请检查运行环境后重试。',
  CHAT_ACCESS_CHANGED: '会话权限或发布版本已变更。请刷新页面，确认仍能访问该智能体后重试。',
  CHAT_DISPATCH_BUSY: '提交服务正忙，本条消息未发送，请稍后重试。',
  CHAT_PREPARATION_FAILED: '会话准备失败，本条消息未发送，请检查底座连接和智能体配置后重试。',
  OFFICIAL_RUNTIME_HTTP_404: '运行服务找不到这段会话。请核对历史会话，或新建会话继续。',
  SESSION_NOT_FOUND: '会话已失效或无法访问。请核对工作空间，或新建会话继续。',
  SESSION_CONFIGURATION_CHANGED: '当前会话无法沿用更新后的配置。请刷新核对最新版本，必要时新建会话。历史记录仍保留。',
  SESSION_ENGINE_MISMATCH: '当前会话与新的执行底座不兼容。请新建会话继续，原会话记录仍保留。',
  INVALID_SCRIPT_MODE: '无法识别权限策略，请重新选择。',
  PYTHON_NOT_AUTHORIZED: '此会话无法执行脚本。请检查沙箱是否可用，并在未绑定 MCP 或长期记忆的个人调试中重试。',
  KNOWLEDGE_ENTRY_MEMBER_ONLY: '仅入口智能体可以挂载知识库，请检查负责人和挂载配置。',
  KNOWLEDGE_UNAVAILABLE: '知识库服务暂不可用，请稍后重试。',
  KNOWLEDGE_BASE_NOT_FOUND: '知识库已删除或不可用，请在知识库标签页检查挂载。',
  KNOWLEDGE_VERSION_CONFLICT: '知识库版本已变化，请核对后重新挂载。',
  KNOWLEDGE_SCOPE_DENIED: '当前会话无法访问知识库，请确认权限和挂载后新建会话。',
  KNOWLEDGE_VERIFIED_MEMBER_REQUIRED: '含知识库的智能体仅供已验证的租户成员使用。',
  KNOWLEDGE_MESSAGE_TOO_LONG: '问题过长，请精简后再试。',
  KNOWLEDGE_BUSY: '知识库正在处理其他请求，请稍后重试。',
  SANDBOX_UNSUPPORTED_TEAM: '当前运行环境只支持单个智能体。请返回编排，只保留一个成员并保存。如需保留团队，请联系管理员启用支持多成员协作的运行环境。',
  SANDBOX_UNSUPPORTED_MEMORY: '当前运行环境不支持长期记忆。请联系管理员核对记忆绑定和运行环境。',
  SANDBOX_UNSUPPORTED_EXECUTION_STRATEGY: '当前运行环境不支持此执行设置。请返回编排，选择「自主执行」，清空「执行限制」中的超时和 Token 上限后保存。',
  SANDBOX_UNSUPPORTED_MODEL_OR_BUDGET: '请使用固定模型版本，并将最大轮次设为 1 至 32。',
  SANDBOX_UNSUPPORTED_TEAM_OR_MEMORY: '隔离模式暂不支持团队协作或长期记忆。',
  SANDBOX_UNSUPPORTED_TOOL_POLICY: '当前工具授权无法在隔离环境执行，请检查工具白名单和绑定版本。',
  SANDBOX_SCRIPT_DISABLED: '当前隔离环境未启用获批脚本执行。',
  SANDBOX_SESSION_MODE_MISMATCH: '会话与当前隔离模式不匹配，请新建会话。',
  SANDBOX_UNAVAILABLE: '隔离节点不可用，本次请求已停止。',
  INVALID_AGENT_RUNTIME: '请选择受支持的应用执行底座。',
  NATIVE_COMPACTION_INVALID: '上下文压缩参数无效，请在执行底座下检查取值范围。',
  NATIVE_COMPACTION_ENGINE_MISMATCH: '压缩参数与当前执行底座不匹配，请恢复默认设置后重新配置。',
  NATIVE_COMPACTION_UNSUPPORTED: '当前执行配置无法使用自定义压缩参数，请恢复默认设置或调整执行配置。',
  FIXED_TEAM_REQUIRES_AGENTSCOPE: '当前运行环境只允许 AgentScope 团队。使用 Pi 或 Google ADK 团队需启用「仅执行时隔离」。',
  MODEL_DEFAULT_UNAVAILABLE: '未找到可用的默认模型，请在「模型管理」设置默认模型或逐项指定模型。',
  MODEL_DEPLOYMENT_UNAVAILABLE: '模型连接已失效，请在编排中重新选择可用模型并保存。',
  MODEL_CREDENTIAL_UNAVAILABLE: '模型凭据已失效，请在模型管理中检查连接。',
  TEAM_DELEGATION_CONFIRMATION_UNSUPPORTED: '当前团队不支持委派前确认，请检查委派授权。',
  MODEL_ROLES_REQUIRE_EXECUTION: '当前执行配置需要「仅执行时隔离」运行环境。',
  MODEL_ROLES_TOKEN_BUDGET_UNSUPPORTED: '当前执行方式不支持单独设置 Token 上限，请清空后保存。',
  MODEL_ROLES_LEADER_UNSUPPORTED: '当前执行方式仅支持主智能体作为团队负责人。',
  MODEL_ROLES_MEMORY_UNSUPPORTED: '当前执行方式不支持外部记忆，请移除记忆绑定。',
  EXECUTION_STRATEGY_REQUIRES_AGENTSCOPE: '当前执行设置需要 AgentScope，请调整执行底座。',
  MEMORY_REQUIRES_AGENTSCOPE: '使用记忆需要 AgentScope，请调整执行底座。',
  MODEL_PROTOCOL_REQUIRES_AGENTSCOPE: '当前模型连接协议需要 AgentScope。请调整执行底座或选择兼容的对话模型。',
  AGENT_RUNTIME_UNAVAILABLE: '所选底座暂不可用，请检查运行网关或更换底座。',
  AGENT_RUNTIME_MISMATCH: '运行服务返回的底座与应用配置不一致，请核对运行环境。',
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

export function publicationErrorText(error: unknown, action: 'publish' | 'rollback' | 'read'): string {
  const read = action === 'read';
  const unknown = read
    ? '暂时无法读取版本信息。请重新加载，若仍失败，请联系管理员检查发布服务。'
    : '暂时无法确认操作结果。请刷新「版本记录」核对当前正式版，确认前不要重复提交。';
  if (!(error instanceof ApiError)) return unknown;

  // Older platforms wrapped the execution reason in both the code and the display text.
  const code = error.code || /^操作未完成（([A-Z0-9_]+)）$/.exec(error.message)?.[1] || error.message;
  const reason = code.replace(/^PUBLICATION_LOAD_FAILED_/, '');
  if (reason === 'PUBLICATION_REQUIRES_AGENTSCOPE')
    return '当前发布服务版本尚未支持所选底座。请联系管理员升级发布服务后重试。';
  if (reason === 'AGENT_RUNTIME_UNAVAILABLE')
    return '所选执行底座暂不可用，正式版未切换。请联系管理员检查网关中的底座启用状态和服务连接。';
  if (reason === 'AGENT_RUNTIME_MISMATCH' || reason === 'PUBLICATION_CONFIGURATION_MISMATCH')
    return '网关返回的执行配置与所选版本不一致，正式版未切换。请联系管理员核对执行底座和版本。';
  if (reason === 'SANDBOX_UNSUPPORTED_TEAM') {
    return action === 'rollback'
      ? '当前运行环境只支持单个智能体，无法回退到这个团队版本。请选择其他版本，或联系管理员启用支持团队的运行环境。'
      : '当前运行环境只支持单个智能体，无法发布团队配置。\n' +
        '要保留团队，请联系管理员启用支持多成员协作的运行环境。\n' +
        '请点击「返回编排」，移除其他成员。若草稿原本只有一个成员，请点击「转为单智能体」。保存后重新发布。';
  }
  if (code === 'DELIVERY_RESULT_UNKNOWN' || code === 'IDEMPOTENCY_CONFLICT') return unknown;
  if (code === 'PUBLICATION_POINTER_CONFLICT' || code === 'REVISION_CONFLICT')
    return '草稿或正式版已更新。请刷新并核对最新版本后再操作。';
  if (error.status === 401) return '登录已过期，请重新登录后核对当前正式版。';
  if (error.status === 403) return '当前账号无权执行此操作。请联系空间管理员核对应用权限。';
  if (error.status === 429) return '操作过于频繁，请稍后刷新版本记录。';
  if (action === 'rollback' && code.startsWith('PUBLICATION_LOAD_FAILED'))
    return '执行服务无法加载所选版本。请选择其他版本，或联系管理员检查该版本的运行环境。';
  if (parameterIssue(error)) return executionErrorText(error);
  // Keep specific platform guidance, never render a raw technical identifier in the dialog.
  const guidance = displayError(error.message);
  if (guidance !== serviceUnavailable) return guidance;
  if (Object.hasOwn(reasons, reason)) return reasons[reason];
  if (code.startsWith('PUBLICATION_LOAD_'))
    return '执行服务未能加载智能体配置。请联系管理员检查执行服务和当前空间的授权。';
  if (error.status === 404) return '找不到所选智能体或版本。请刷新版本记录并核对当前空间。';
  return unknown;
}
