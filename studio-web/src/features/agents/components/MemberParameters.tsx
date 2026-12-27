import { useQuery } from '@tanstack/react-query';
import type { ParameterDefinition, ParameterKey } from '@agent-studio/contracts/legacy';
import { api, ApiError, errorText, parameterNames, type ParameterSettingsView } from '@/shared/api/client';
import { Button, Input } from '@/shared/ui';
import type { AgentDraftMember } from '@/features/agents/types';
import '../styles/member-parameters.css';

type Props = {
  hideSave?: boolean;
  member: AgentDraftMember;
  defaultId?: string;
  contextWindow?: number;
  change: (patch: Partial<AgentDraftMember>) => void;
  onSave: () => void;
  onChooseModel?: () => void;
  saving: boolean;
};

// The member input budget is separate from these provider parameters.
const modelFields = [
  { key: 'max_tokens', label: '最大输出 Token', min: 1, max: 131072, integer: true },
  { key: 'temperature', label: '温度', min: 0, max: 2, integer: false },
  { key: 'top_p', label: 'Top P', min: 0, max: 1, integer: false },
  { key: 'top_k', label: 'Top K', min: 0, max: 1000000, integer: true },
] as const;

function disabledReason(item: ParameterDefinition | undefined, data: ParameterSettingsView) {
  if (item?.disabledReason) return item.disabledReason;
  if (item?.support === 'unverified') return '待确认';
  if (item?.support !== 'supported' || (item.type !== 'number' && item.type !== 'integer')) return '不支持';
  return item.disabledWhen?.find(rule => {
    const dependency = data.definitions.find(field => field.key === rule.key);
    return (data.resolvedParameters?.[rule.key] ?? dependency?.providerDefaultValue) === rule.equals;
  })?.reason;
}

type NumericField = {
  id: string;
  label: string;
  value?: number;
  min: number;
  max: number;
  step?: number;
  disabledReason?: string;
  placeholder?: string;
  saving: boolean;
  onChange: (value?: number) => void;
};

function NumericInput({ id, label, value, min, max, step, disabledReason, placeholder, saving, onChange }: NumericField) {
  const invalid = value != null && (value < min || value > max || (step != null &&
    Math.abs((value - min) / step - Math.round((value - min) / step)) > 1e-8));
  const error = invalid && !disabledReason ? `范围 ${min}–${max}${step ? '，步长 ' + step : ''}` : '';
  const hint = disabledReason && disabledReason !== '不支持' && disabledReason !== '待确认' ? disabledReason : error;
  return (
    <div className="as-member-parameter">
      <label htmlFor={id}>{label}</label>
      <Input id={id} type="number" inputMode={step === 1 ? 'numeric' : 'decimal'}
        aria-label={label === '温度' ? '温度数值' : label}
        min={min} max={max} step={step ?? 'any'} value={value ?? ''}
        disabled={saving || !!disabledReason} aria-invalid={!!error}
        aria-describedby={hint ? id + '-hint' : undefined}
        placeholder={disabledReason ? (hint ? '不可用' : disabledReason) : placeholder ?? '默认'}
        onChange={event => onChange(event.target.value === '' ? undefined : event.target.valueAsNumber)}
      />
      {hint && <small id={id + '-hint'} role={error ? 'alert' : undefined}>{hint}</small>}
    </div>
  );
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

export function MemberParameters({ hideSave = false, member, defaultId, contextWindow, change, onSave, onChooseModel, saving }: Props) {
  const deploymentId = member.deploymentId ?? defaultId;
  const { parameterSettings = {} } = member;
  const query = useQuery({
    queryKey: ['agent-member-parameters', deploymentId],
    queryFn: ({ signal }) => api<ParameterSettingsView>(
      `/deployments/${encodeURIComponent(deploymentId!)}/parameter-settings?operation=chat`,
      { signal },
    ),
    enabled: !!deploymentId,
    staleTime: 30_000,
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

  const fields = modelFields.map(field => {
    const definition = query.data.definitions.find(item => item.key === field.key);
    const reason = disabledReason(definition, query.data);
    const step = definition?.step ?? (field.integer || definition?.type === 'integer' ? 1 : undefined);
    const lower = definition?.min ?? field.min;
    const upper = definition?.max ?? field.max;
    const min = Math.max(field.min, lower + (definition?.exclusiveMin ? step ?? 0 : 0));
    const max = Math.min(field.max, upper - (definition?.exclusiveMax ? step ?? 0 : 0));
    const setting = parameterSettings[field.key];
    const value = setting?.mode === 'custom' && typeof setting.value === 'number' ? setting.value : undefined;
    const inherited = setting?.mode === 'provider-default' ? undefined : query.data.resolvedParameters?.[field.key];
    const fallback = inherited ?? definition?.providerDefaultValue;
    return { key: field.key, label: field.label, min, max, step, value, reason, fallback };
  });
  const incompatible = (Object.keys(parameterSettings) as ParameterKey[]).filter(key =>
    parameterSettings[key]?.mode === 'custom'
    && !fields.some(item => item.key === key && !item.reason && item.value !== undefined),
  );
  const removeIncompatible = () => {
    const next = { ...parameterSettings };
    for (const key of incompatible) delete next[key];
    change({ parameterSettings: next });
  };
  const edit = (key: ParameterKey, value?: number) => {
    const next = { ...parameterSettings };
    if (value === undefined) delete next[key];
    else next[key] = { mode: 'custom', value };
    change({ parameterSettings: next });
  };
  const changed = member.maxInputTokens != null || Object.keys(parameterSettings).length > 0;
  const reset = () => change(member.maxInputTokens == null
    ? { parameterSettings: {} }
    : { parameterSettings: {}, maxInputTokens: undefined });

  return (
    <div className="as-member-parameters">
      {incompatible.length > 0 && (
        <div className="as-parameter-notice" role="alert">
          <span>当前成员不支持自定义「{incompatible.map(key => parameterNames[key] ?? key).join('、')}」，请移除这些参数或切换模型。</span>
          <button type="button" className="as-button" disabled={saving} onClick={removeIncompatible}>移除不兼容参数</button>
        </div>
      )}
      <div className="as-member-parameter-grid">
        <NumericInput id="member-max-input-tokens" label="最大输入 Token"
          min={1} max={contextWindow ?? 2147483647} step={1}
          value={member.maxInputTokens} saving={saving}
          onChange={maxInputTokens => change({ maxInputTokens })}/>
        {fields.map(({ key, label, value, min, max, step, reason, fallback }) => (
          <NumericInput key={key} id={'member-' + key.replaceAll('_', '-')} label={label}
            min={min} max={max} step={step} value={value} disabledReason={reason}
            placeholder={fallback != null ? '默认 ' + fallback : undefined}
            saving={saving} onChange={next => edit(key, next)}/>
        ))}
      </div>
      {(changed || !hideSave) && <div className="parameter-actions">
        <Button variant="ghost" size="sm" disabled={saving || !changed} onClick={reset}>恢复默认</Button>
        {!hideSave && <Button variant="default" size="sm" disabled={saving} onClick={onSave}>
          {saving ? '保存中…' : '保存配置'}
        </Button>}
      </div>}
    </div>
  );
}
