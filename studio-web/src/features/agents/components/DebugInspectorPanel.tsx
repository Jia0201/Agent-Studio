import { useState } from 'react';
import {
  RefreshCw,
  Check,
  Copy,
  Info,
  Power,
  ShieldCheck,
  X,
} from 'lucide-react';
import { Button, Tooltip } from '@/shared/ui';
import { isolationDescriptions, isolationLabels, type AgentRuntimeId } from '@/shared/api/runtimeApi';
import { controlledSessionMode, type SessionIsolationMode } from '@agent-studio/contracts/legacy/agent/sandbox';
import type { AgentEvent } from '@agent-studio/contracts/legacy/agent';
import type { AgentRunView } from '@agent-studio/contracts/legacy/agent/executions';
import { AgentStatusBadge } from './AgentState';
import type { SessionRunner } from '../lib/sessionRunner';

export function DebugInspectorPanel({
  run,
  events,
  sessionId,
  revision,
  dirty,
  deploymentId,
  runtime,
  isolation,
  runner,
  closingSandbox = false,
  sessionBusy = false,
  submissionUnknown,
  submitting,
  onReconcile,
  onCloseSandbox,
  onRefresh,
  onClose,
}: {
  run?: AgentRunView | null;
  events: AgentEvent[];
  sessionId?: string | null;
  revision: number;
  dirty: boolean;
  deploymentId?: string | null;
  runtime?: AgentRuntimeId;
  isolation?: SessionIsolationMode;
  runner?: SessionRunner;
  closingSandbox?: boolean;
  sessionBusy?: boolean;
  submissionUnknown: boolean;
  submitting: boolean;
  onReconcile: () => void;
  onCloseSandbox?: () => void;
  onRefresh?: () => void;
  onClose?: () => void;
}) {
  const [copiedKey, setCopiedKey] = useState('');
  const controlled = controlledSessionMode(isolation);
  const gateway = controlled && (!runner || runner === 'gateway');

  const copyText = async (key: string, value?: string | null) => {
    if (!value) return;
    try {
      await navigator.clipboard.writeText(value);
      setCopiedKey(key);
      setTimeout(() => setCopiedKey((prev) => (prev === key ? '' : prev)), 1600);
    } catch {
      // Clipboard may be unavailable.
    }
  };

  const shortId = (value?: string | null) =>
    value ? (value.length > 16 ? `${value.slice(0, 14)}…` : value) : '未创建';

  return (
    <aside className="as-debug-panel" aria-label="执行详情">
      <header className="as-debug-panel__head">
        <div className="as-debug-panel__title">
          <strong>执行详情</strong>
          {run ? (
            <AgentStatusBadge status={run.status} />
          ) : (
            <span className="as-debug-idle-pill">待命</span>
          )}
        </div>
        {onRefresh && <Tooltip content="刷新运行状态">
          <button type="button" className="as-icon-button" aria-label="刷新运行状态" onClick={onRefresh}>
            <RefreshCw />
          </button>
        </Tooltip>}
        {onClose && (
          <Tooltip content="收起执行详情">
            <button
              type="button"
              className="as-icon-button"
              aria-label="收起执行详情"
              onClick={onClose}
            >
              <X />
            </button>
          </Tooltip>
        )}
      </header>

      <div className="as-debug-panel__scroll">
        {submissionUnknown && (
          <div className="as-run-error as-debug-reconcile" role="alert">
            <strong>提交结果未知</strong>
            <p>保留原幂等键核对本次提交，不创建另一项生成任务。</p>
            <Button
              size="sm"
              variant="outline"
              disabled={submitting}
              onClick={onReconcile}
            >
              核对本次提交
            </Button>
          </div>
        )}

        <section className="as-debug-card" aria-label="运行概要">
          <header className="as-debug-card__head">
            <span>
              <Info aria-hidden="true" />
              运行概要
            </span>
            <span className="as-debug-card__tag">
              {deploymentId ? '已发布版本' : dirty ? '草稿未保存' : `草稿 r${revision}`}
            </span>
          </header>

          <dl className="as-debug-kv">
            <div>
              <dt>平台隔离策略</dt>
              <dd>
                {isolation ? (
                  <span className="as-sandbox-badge" data-isolation={isolation} title={isolationDescriptions[isolation]}>
                    {controlled && <ShieldCheck aria-hidden="true" />}
                    <span>{isolationLabels[isolation]}</span>
                  </span>
                ) : (
                  <span className="as-debug-muted">策略未确认</span>
                )}
              </dd>
            </div>
            <div>
              <dt>执行底座</dt>
              <dd>
                <span>
                  {runner === 'managed'
                    ? 'AgentScope 原生服务'
                    : runner === 'mismatch' ? '会话模式不符'
                    : runner === 'unconfirmed' ? '未确认'
                    : runtime === 'pi'
                    ? 'Pi Agent'
                    : runtime === 'google-adk'
                      ? 'Google ADK'
                      : runtime === 'agentscope'
                        ? controlled ? 'AgentScope Harness' : 'AgentScope'
                        : '未确认'}
                </span>
              </dd>
            </div>
            <div>
              <dt>Session ID</dt>
              <dd>
                <code title={sessionId ?? undefined}>{shortId(sessionId)}</code>
                {sessionId && (
                  <Tooltip
                    content={copiedKey === 'session' ? '已复制' : '复制 Session ID'}
                  >
                    <button
                      type="button"
                      className="as-debug-copy"
                      aria-label="复制 Session ID"
                      onClick={() => void copyText('session', sessionId)}
                    >
                      {copiedKey === 'session' ? <Check /> : <Copy />}
                    </button>
                  </Tooltip>
                )}
              </dd>
            </div>
            <div>
              <dt>Trace ID</dt>
              <dd>
                <code title={run?.traceId}>{run?.traceId ? shortId(run.traceId) : '未采集'}</code>
                {run?.traceId && (
                  <Tooltip
                    content={copiedKey === 'trace' ? '已复制' : '复制 Trace ID'}
                  >
                    <button
                      type="button"
                      className="as-debug-copy"
                      aria-label="复制 Trace ID"
                      onClick={() => void copyText('trace', run.traceId)}
                    >
                      {copiedKey === 'trace' ? <Check /> : <Copy />}
                    </button>
                  </Tooltip>
                )}
              </dd>
            </div>
            <div>
              <dt>配置标识</dt>
              <dd>
                <code title={run?.applicationVersionId ?? undefined}>
                  {run?.applicationVersionId
                    ? shortId(run.applicationVersionId)
                    : '运行时记录'}
                </code>
              </dd>
            </div>
            <div>
              <dt>持久事件</dt>
              <dd>
                <span className="as-debug-count">{events.length}</span>
              </dd>
            </div>
          </dl>
          {gateway && sessionId && onCloseSandbox && (
            <div className="as-debug-card__foot">
              <Button
                size="sm"
                variant="outline"
                loading={closingSandbox}
                loadingLabel="关闭中…"
                disabled={closingSandbox || submitting || sessionBusy || submissionUnknown}
                onClick={onCloseSandbox}
              >
                <Power aria-hidden="true" />
                {isolation === 'required' ? '关闭并回收沙箱容器' : '关闭网关会话'}
              </Button>
            </div>
          )}
        </section>
      </div>
    </aside>
  );
}
