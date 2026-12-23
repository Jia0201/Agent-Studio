import { useId } from 'react';
import { HelpTooltip } from '@/shared/ui/HelpTooltip';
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
  const messages = value.harnessCompaction?.triggerMessages ?? 50;
  function rule() {
    if (runtime === 'google-adk') {
      const overlap = adk.overlapSize ? `下次生成摘要时回看上次末尾的 ${adk.overlapSize} 轮。` : '下次生成摘要时不回看上一段。';
      return `启用后，每新增 ${adk.compactionInterval} 轮对话生成一次摘要。${overlap}当前按轮次触发，无额外的 Token 阈值。`;
    }
    if (runtime === 'pi') {
      const threshold = (65536 - pi.reserveTokens).toLocaleString('zh-CN');
      const keep = pi.keepRecentTokens.toLocaleString('zh-CN');
      return `启用后，估算用量超过 ${threshold} Token 时尝试压缩，约保留最近 ${keep} Token 的消息。触发阈值为网关上下文窗口（65,536）减去预留 Token。`;
    }
    const trigger = messages ? `累计 ${messages} 条消息（含工具调用）或达到 Token 阈值时压缩，先到先触发。填 0 只关闭消息数触发。`
      : '已关闭按消息数触发。达到 Token 阈值时仍会触发压缩。';
    return `${trigger}未获取模型窗口大小时，默认阈值为估算用量 160,000 Token。通常保留最近 20 条消息。`;
  }
  const hint = error || unavailable || rule();
  return <fieldset className="exe-context" disabled={disabled} aria-label="上下文压缩">
    <div className="exe-context-title">
      <strong>上下文压缩</strong>
      {!unavailable && <HelpTooltip label="压缩规则" content={hint}/>}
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
      </> : field('触发消息数', messages, 0, 4096,
        triggerMessages => onChange({...value, harnessCompaction:{triggerMessages}}))}
    </div>}
    {error || unavailable ? <small id={hintId} role={error ? 'alert' : undefined}>{hint}</small>
      : <span id={hintId} className="sr-only">{hint}</span>}
  </fieldset>;
}
