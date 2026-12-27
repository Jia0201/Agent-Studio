import { isMcpWorkspaceConfiguration, type McpWorkspaceConfiguration } from '@agent-studio/contracts/mcp/workspace';

function checkEndpoint(url?: string) {
  if (url === undefined) return;
  let endpoint: URL;
  try { endpoint = new URL(url); }
  catch { throw new Error('MCP 服务地址格式不正确。'); }
  if (endpoint.username || endpoint.password || endpoint.search || endpoint.hash)
    throw new Error('MCP 服务地址不能包含登录信息、查询参数或片段。');
}

/** Only the editable configuration is recreated. IDs, versions, authorizations and test results never cross spaces. */
export function parseMcpTemplate(raw: unknown): McpWorkspaceConfiguration {
  if (!raw || typeof raw !== 'object' || !('formatVersion' in raw) || raw.formatVersion !== 'mcp-workspace-template/1'
      || !('requiredCredentialBindings' in raw) || !Array.isArray(raw.requiredCredentialBindings)
      || !('mcpConfigurationTemplate' in raw))
    throw new Error('请选择从 MCP 管理导出的配置模板。');
  const draft = raw.mcpConfigurationTemplate;
  if (!isMcpWorkspaceConfiguration(draft) || !draft.name.trim())
    throw new Error('MCP 名称、来源或工具配置不正确。');
  if (draft.authentication && draft.authentication.type !== 'none')
    throw new Error('请移除凭据，导入后重新绑定。');
  if (new Set(draft.tools.map(tool => tool.name)).size !== draft.tools.length)
    throw new Error('同一 MCP 内的工具名称不能重复。');
  if (draft.sourceType === 'remote_mcp') checkEndpoint(draft.connection?.url);
  else for (const tool of draft.tools) {
    if (tool.authentication && tool.authentication.type !== 'none')
      throw new Error('请移除工具凭据，导入后重新绑定。');
    checkEndpoint(tool.request?.url);
  }
  return { ...draft, name: draft.name.trim() };
}
