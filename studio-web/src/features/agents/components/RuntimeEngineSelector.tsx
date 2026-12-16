import { useEffect, useState } from 'react';
import { Cpu, ShieldCheck } from 'lucide-react';
import { Select } from '@/shared/ui';
import { controlledSessionMode, gatewaySessionMatches } from '@agent-studio/contracts/legacy/agent/sandbox';
import {
  bindAgentRuntime,
  FALLBACK_RUNTIMES,
  fetchAgentRuntimes,
  isolationDescriptions,
  isolationLabels,
  isolationPolicy,
  selectActiveAgentRuntime,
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
  agentId,
  value,
  onChange,
  compact = false,
  editor = false,
  disabled = false,
  onEngineChanged,
  onStatusLoaded,
  session,
}: {
  agentId?: string | null;
  value?: AgentRuntimeId;
  onChange?: (runtimeId: AgentRuntimeId) => void;
  compact?: boolean;
  editor?: boolean;
  disabled?: boolean;
  onEngineChanged?: (runtimeId: AgentRuntimeId) => void;
  onStatusLoaded?: (payload: AgentRuntimesPayload, connected: boolean) => void;
  session?: { officialSessionId: string; officialRuntimeSessionId: string } | null;
}) {
  const [state, setState] = useState<AgentRuntimesPayload>(FALLBACK_RUNTIMES);
  const [connected, setConnected] = useState(false);
  const [switching, setSwitching] = useState(false);
  const [error, setError] = useState('');

  useEffect(() => {
    const controller = new AbortController();
    void fetchAgentRuntimes(controller.signal).then(({ payload, connected: ok }) => {
      if (!controller.signal.aborted) {
        setState(payload);
        setConnected(ok);
        onStatusLoaded?.(payload, ok);
      }
    });
    return () => controller.abort();
  }, []);

  const mode = connected ? isolationPolicy(state) : undefined;
  const controlled = controlledSessionMode(mode);
  const mismatch = session && controlled && (session.officialSessionId !== session.officialRuntimeSessionId ||
    !gatewaySessionMatches(mode, session.officialRuntimeSessionId));
  const badge = mode && !mismatch ? (
    <span className="as-sandbox-badge" data-isolation={mode} title={isolationDescriptions[mode]}>
      {controlled && <ShieldCheck aria-hidden="true"/>}
      <span>{isolationLabels[mode]}</span>
    </span>
  ) : <span className="as-debug-muted">{mismatch ? '会话模式不符' : '策略未确认'}</span>;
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
      setState(updated);
      onEngineChanged?.(next);
    } catch (cause) {
      setError(cause instanceof Error ? cause.message : String(cause));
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
                {!item.available && connected ? ' (离线)' : ''}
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
          当前选择 <strong>{controlled ? runnerLabel : current.displayName}</strong>（{current.license}）。
          {mode ? isolationDescriptions[mode] : '暂未确认平台隔离策略。'}
          底座随配置版本保存并作用于新会话。
        </p>
      )}
      {error && <span role="alert">{error}</span>}
    </div>
  );
}
