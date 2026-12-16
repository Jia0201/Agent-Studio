import { useQuery } from '@tanstack/react-query';
import type { ParameterDefinition, ParameterKey } from '@agent-studio/contracts/legacy';
import { api, ApiError, errorText, parameterNames, type ParameterSettingsView } from '@/shared/api/client';
import { ParameterControls } from '@/features/playground/ParameterControls';
import type { AgentDraftMember } from '@/features/agents/types';
import '../styles/member-parameters.css';

type Props = {
  hideSave?: boolean;
  member: AgentDraftMember;
  change: (patch: Partial<AgentDraftMember>) => void;
  onSave: () => void;
  onChooseModel?: () => void;
  saving: boolean;
};

// Keep this subset aligned with the fields LegacyDefinitions maps into an Agent model pin.
// System instructions and tools have separate controls in the member editor.
const agentParameters = new Set<ParameterKey>(['temperature', 'top_p', 'max_tokens']);

function memberDefinition(item: ParameterDefinition): ParameterDefinition {
  if (item.support !== 'supported') return item;
  if (!agentParameters.has(item.key)) {
    return { ...item, support: 'unsupported', disabledReason: 'Agent 暂不支持此参数' };
  }
  if (item.disabledReason) return { ...item, support: 'unsupported' };
  return item;
}

function loadingError(error: Error) {
  if (error instanceof ApiError) {
    if (error.status === 403 || error.status === 404) {
      return '当前成员的模型不可用或无权访问，请在「Agent 配置」中重新选择模型。';
    }
    if (error.code === 'OPERATION_UNSUPPORTED') {
      return '当前模型不支持对话，请在「Agent 配置」中重新选择模型。';
    }
    if (error.code?.startsWith('PARAMETER_')) {
      return '模型的默认参数与当前配置不一致，请在模型广场检查个人默认参数。';
    }
    return '未能读取模型参数，请稍后重新加载。';
  }
  return errorText(error);
}

export function MemberParameters({ hideSave = false, member, change, onSave, onChooseModel, saving }: Props) {
  const { deploymentId, parameterSettings = {} } = member;
  const query = useQuery({
    queryKey: ['agent-member-parameters', deploymentId],
    queryFn: ({ signal }) => api<ParameterSettingsView>(
      `/deployments/${encodeURIComponent(deploymentId!)}/parameter-settings?operation=chat`,
      { signal },
    ),
    enabled: !!deploymentId,
    retry: false,
  });
  if (!deploymentId) return <p className="as-inline-note">请先在「Agent 配置」中选择模型。</p>;
  if (query.isPending) return <p role="status">正在加载模型参数…</p>;
  if (query.isError) {
    return (
      <div className="as-parameter-notice" role="alert">
        <span>{loadingError(query.error)}</span>
        {onChooseModel && <button type="button" className="as-button" onClick={onChooseModel}>重新选择模型</button>}
        <button type="button" className="as-button" disabled={query.isFetching} onClick={() => void query.refetch()}>重新加载</button>
      </div>
    );
  }

  const definitions = query.data.definitions
    .filter(item => item.key !== 'system' && item.key !== 'tools')
    .map(memberDefinition);
  const incompatible = (Object.keys(parameterSettings) as ParameterKey[]).filter(key =>
    parameterSettings[key]?.mode === 'custom'
    && !definitions.some(item => item.key === key && item.support === 'supported'),
  );
  const removeIncompatible = () => {
    const next = { ...parameterSettings };
    for (const key of incompatible) delete next[key];
    change({ parameterSettings: next });
  };

  return (
    <div className="as-member-parameters">
      {incompatible.length > 0 && (
        <div className="as-parameter-notice" role="alert">
          <span>当前成员不支持自定义「{incompatible.map(key => parameterNames[key] ?? key).join('、')}」，请移除这些参数或切换模型。</span>
          <button type="button" className="as-button" disabled={saving} onClick={removeIncompatible}>移除不兼容参数</button>
        </div>
      )}
      <ParameterControls
        showSave={!hideSave}
        definitions={definitions}
        personal={query.data.personalDefaults}
        value={parameterSettings}
        change={settings => change({ parameterSettings: settings })}
        onSave={onSave}
        busy={saving}
        saveLabel="保存配置"
        defaultMode="custom"
      />
    </div>
  );
}
