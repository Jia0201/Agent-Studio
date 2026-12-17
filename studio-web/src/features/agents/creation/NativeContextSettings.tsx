import { useId } from 'react';
import { initialExecution, type ExecutionDraft } from './execution';
import { clearCompaction, contextUnavailable, hasCompaction, runtimeSettingError, type ContextScope } from './nativeContext';
import './execution.css';

type Props = ContextScope & {
  value?: ExecutionDraft;
  onChange: (next: ExecutionDraft) => void;
  disabled?: boolean;
};

export function NativeContextSettings({value = initialExecution(), onChange, disabled, ...scope}: Props) {
  const hintId = useId();
  const runtime = scope.runtime ?? 'agentscope';
  const unavailable = contextUnavailable(value, scope);
  const error = runtimeSettingError(value, scope);
  const adk = value.adkCompaction ?? {compactionInterval:8, overlapSize:0};
  const pi = value.piCompaction ?? {reserveTokens:16384, keepRecentTokens:20000};
  function field(title: string, n: number, min: number, max: number, apply: (v: number) => void) {
    return <label>{title}
      <input aria-label={title} aria-describedby={hintId} type="number" inputMode="numeric" required min={min} max={max} step={1}
        value={Number.isFinite(n) ? n : ''} onChange={e => apply(e.target.valueAsNumber)}/>
    </label>;
  }
  const hint = runtime === 'google-adk' ? '按用户对话轮次压缩事件。重叠轮数决定下次摘要回看上个窗口的最后几轮。'
    : runtime === 'pi' ? '预留后续推理空间，保留最近的消息。两项之和须小于 65536。'
    : '消息数包含工具调用。触发值应大于保留的 20 条消息，填 0 关闭按消息数触发。';
  return <fieldset className="exe-context" disabled={disabled} aria-label="上下文压缩">
    <div className="exe-context-title">
      <strong>上下文压缩</strong>
      {!unavailable && <span>{runtime === 'google-adk' ? 'Google ADK' : runtime === 'pi' ? 'Pi' : 'AgentScope Harness'}</span>}
      {hasCompaction(value) && <button type="button" onClick={() => onChange(clearCompaction(value))}>恢复默认设置</button>}
    </div>
    {!unavailable && <div className="exe-limits">
      {runtime === 'google-adk' ? <>
        {field('压缩间隔（轮）', adk.compactionInterval, 1, 100, compactionInterval =>
          onChange({...value, adkCompaction:{...adk, compactionInterval}}))}
        {field('重叠轮数', adk.overlapSize, 0, 99, overlapSize =>
          onChange({...value, adkCompaction:{...adk, overlapSize}}))}
      </> : runtime === 'pi' ? <>
        {field('预留 Token', pi.reserveTokens, 0, 65535, reserveTokens =>
          onChange({...value, piCompaction:{...pi, reserveTokens}}))}
        {field('保留最近消息 Token', pi.keepRecentTokens, 0, 65535, keepRecentTokens =>
          onChange({...value, piCompaction:{...pi, keepRecentTokens}}))}
      </> : field('触发消息数', value.harnessCompaction?.triggerMessages ?? 50, 0, 4096,
        triggerMessages => onChange({...value, harnessCompaction:{triggerMessages}}))}
    </div>}
    <small id={hintId} role={error ? 'alert' : undefined}>{error || unavailable || hint}</small>
  </fieldset>;
}
