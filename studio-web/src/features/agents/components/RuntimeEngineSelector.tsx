import { errorText } from '@/shared/api/client';
import { useEffect, useState } from 'react';
import { Cpu, ShieldCheck } from 'lucide-react';
import { Select, Tooltip } from '@/shared/ui';
import { controlledSessionMode } from '@agent-studio/contracts/legacy/agent/sandbox';
import { sessionRunner, type SessionIdentity, type SessionRunner } from '../lib/sessionRunner';
import {
  bindAgentRuntime,
  FALLBACK_RUNTIMES,
  fetchAgentRuntimes,
  isolationDescriptions,
  isolationLabels,
  isolationPolicy,
  selectActiveAgentRuntime,
  type AgentRuntimeCatalog,
  type AgentRuntimeId,
  type AgentRuntimesPayload,
} from '@/shared/api/runtimeApi';

const LABELS: Record<AgentRuntimeId, string> = {
  agentscope: 'AgentScope',
  pi: 'Pi Agent',
  'google-adk': 'Google ADK',
};

const RUNNER_LABELS: Record<string, string> = {
  harness: 'AgentScope Harness 2.0.5',
  pi: 'Pi Agent',
  'google-adk': 'Google ADK',
};

export function RuntimeEngineSelector({
  catalog,
  agentId,
  value,
  onChange,
  compact = false,
  editor = false,
  disabled = false,
  onEngineChanged,
  onStatusLoaded,
  session,
  runner,
  managedAccess,
}: {
  catalog?: AgentRuntimeCatalog;
  agentId?: string | null;
  value?: AgentRuntimeId;
  onChange?: (runtimeId: AgentRuntimeId) => void;
  compact?: boolean;
  editor?: boolean;
  disabled?: boolean;
  onEngineChanged?: (runtimeId: AgentRuntimeId) => void;
  onStatusLoaded?: (payload: AgentRuntimesPayload, connected: boolean) => void;
  session?: SessionIdentity | null;
  runner?: SessionRunner;
  managedAccess?: {files: boolean; python: boolean};
}) {
  const [local, setLocal] = useState<AgentRuntimeCatalog>({payload:FALLBACK_RUNTIMES, connected:false});
  const {payload:state, connected} = catalog ?? local;
  const [switching, setSwitching] = useState(false);
  const [error, setError] = useState('');

  // The workbench supplies its query even while loading. Standalone selectors load their own.
  const standalone = catalog === undefined;
  useEffect(() => {
    if (!standalone) return;
    const controller = new AbortController();
    void fetchAgentRuntimes(controller.signal).then(result => {
      if (!controller.signal.aborted) {
        setLocal(result);
        onStatusLoaded?.(result.payload, result.connected);
      }
    });
    return () => controller.abort();
  }, [standalone]);

  const mode = connected ? isolationPolicy(state) : undefined;
  const controlled = controlledSessionMode(mode);
  const route = session && controlled ? sessionRunner(mode, session) : runner;
  const managed = mode === 'execution' && route === 'managed';
  const mismatch = route === 'mismatch' || (route === 'managed' && mode && !managed);
  const managedDescription = managedAccess
    ? [managedAccess.files ? '可上传附件。' : '附件权限尚未确认，请检查文件服务授权。',
       managedAccess.python ? '脚本仅在沙箱中执行。' : '脚本执行尚未启用，请检查当前应用的权限策略。'].join('')
    : '此入口可发送文字。附件和权限策略请在工作台个人调试中查看。';
  const description = managed ? managedDescription : mode === 'required'
    ? isolationDescriptions.required + '暂不支持固定团队、长期记忆和高级执行策略。'
    : mode ? isolationDescriptions[mode] : '暂未确认平台隔离策略。';
  const badge = mode && !mismatch && route !== 'unconfirmed' ? (
    managed ? <Tooltip content={description}>
      <span className="as-sandbox-badge" data-isolation={mode} tabIndex={0}>AgentScope 原生服务</span>
    </Tooltip> : <span className="as-sandbox-badge" data-isolation={mode} title={description}>
      {controlled && <ShieldCheck aria-hidden="true"/>}
      <span>{isolationLabels[mode]}</span>
    </span>
  ) : <span className="as-debug-muted">{mismatch ? '会话模式不符' : route === 'unconfirmed' ? '会话方式未确认' : '策略未确认'}</span>;
  const locked = disabled || switching || (!onChange && (!connected || controlled));
  const currentId: AgentRuntimeId =
    value ??
    (agentId ? state.bindings[agentId] : undefined) ??
    state.activeRuntime ??
    'agentscope';

  const current =
    state.runtimes.find((item) => item.id === currentId) ?? state.runtimes[0];

  const handleChange = async (nextValue: string) => {
    const next = nextValue as AgentRuntimeId;
    if (next === currentId || switching) return;
    setError('');
    if (onChange) {
      onChange(next);
      onEngineChanged?.(next);
      return;
    }
    if (!connected || controlled) return;
    setSwitching(true);
    try {
      const updated = agentId
        ? await bindAgentRuntime(agentId, next)
        : await selectActiveAgentRuntime(next);
      setLocal({payload:updated, connected:true});
      onEngineChanged?.(next);
    } catch (cause) {
      setError(errorText(cause));
    } finally {
      setSwitching(false);
    }
  };

  if (compact) {
    return (
      <div
        className="as-runtime-selector as-runtime-selector--compact"
        style={{ display: 'inline-flex', alignItems: 'center', gap: 6 }}
      >
        <Cpu aria-hidden="true" style={{ width: 14, height: 14 }} />
        <Select
          aria-label="执行底座"
          value={currentId}
          disabled={locked}
          onValueChange={(val) => void handleChange(val)}
        >
          {state.runtimes
            .filter((item) => item.enabled)
            .map((item) => (
              <option key={item.id} value={item.id}>
                {LABELS[item.id] ?? item.displayName}
                {item.version ? ` ${item.version}` : ''}
                {!managed && !item.available && connected ? ' (离线)' : ''}
              </option>
            ))}
        </Select>
        {badge}
        {error && (
          <span role="alert" style={{ fontSize: 11, color: '#a4403b' }}>
            {error}
          </span>
        )}
      </div>
    );
  }

  const runnerLabel =
    current?.runner && RUNNER_LABELS[current.runner]
      ? RUNNER_LABELS[current.runner]
      : current?.displayName;

  return (
    <div className="as-field as-runtime-selector">
      <div className="as-runtime-selector__head">
        <label htmlFor="agent-runtime-engine">
          执行底座{!editor && '（AgentScope / Pi / Google ADK 并存）'}
        </label>
        {!editor && badge}
      </div>
      <Select
        aria-label="执行底座"
        value={currentId}
        disabled={locked}
        onValueChange={(val) => void handleChange(val)}
      >
        {state.runtimes
          .filter((item) => item.enabled)
          .map((item) => (
            <option key={item.id} value={item.id}>
              {item.displayName}{item.version && ` (${item.version})`}
              {!connected ? ' · 状态未确认' : !item.available ? ' · 未连接' : !editor ? ' · 就绪' : ''}
            </option>
          ))}
      </Select>
      {!editor && current && (
        <p className="as-muted" style={{ fontSize: 12 }}>
          当前选择 <strong>{managed ? 'AgentScope 原生服务' : controlled ? runnerLabel : current.displayName}</strong>（{current.license}）。
          {description}
          执行底座随应用配置一起保存。
        </p>
      )}
      {error && <span role="alert">{error}</span>}
    </div>
  );
}
