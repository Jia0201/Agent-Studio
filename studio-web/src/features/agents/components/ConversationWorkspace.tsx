import { ScriptModePicker } from './ScriptModePicker';
import type { ScriptModeControl } from '../hooks/useAgentPython';
import type { ToolReview } from '../hooks/useToolConfirmations';
import { ToolConfirmationPanel } from './ToolConfirmationPanel';
import { SubmissionFeedback } from '@/shared/ui/SubmissionFeedback';
import { AgentAvatar } from './AgentIconPicker';
import {
  AlertCircle,
  ArrowUp,
  Check,
  Copy,
  MessageSquarePlus,
  Monitor,
  RefreshCw,
  Smartphone,
  Sparkles,
  Square,
} from 'lucide-react';
import { Tooltip } from '@/shared/ui';
import { useEffect, useRef, useState, type FormEvent, type KeyboardEvent } from 'react';
import { CitedAnswer } from '@/features/knowledge/CitedAnswer';
import { A2uiMessage } from '@/shared/ui/A2uiMessage';
import { formatA2uiUserAction, type A2uiUserAction } from '@agent-studio/contracts/a2ui';
import { SessionDownloads, SessionFileNotice, SessionFilePicker, type SessionFileDraft } from '@/shared/ui/SessionFiles';
import type { AgentIcon } from '@agent-studio/contracts/legacy/agent/applications';
import type {
  AgentMessageView,
  AgentRunView,
  DataState,
} from '@/features/agents/types';
import type { PlanProgress } from '../hooks/useAgentDebug';
import { AgentDataState, AgentSkeleton, AgentStatusBadge } from './AgentState';
import type { AgentRuntimeId } from '@/shared/api/runtimeApi';
import { RuntimeEngineSelector } from './RuntimeEngineSelector';

const STARTER_PROMPTS = [
  '介绍一下你的核心能力与适用场景',
  '帮我梳理一个典型的业务处理流程',
  '给我演示一次快速任务拆解与执行',
] as const;

export function AgentConversationWorkspace({
  hideModeSwitch = false,
  agentId,
  agentName,
  agentGoal,
  agentIcon,
  runtime,
  experienceMode = false,
  state,
  messages,
  run,
  progress,
  toolReview,
  sessionId,
  mode,
  draft,
  files,
  scriptControl,
  disabled,
  submitting,
  cancelPending,
  disabledReason,
  connectionNotice,
  error,
  onModeChange,
  onDraftChange,
  onSend,
  onSendText,
  onCancel,
  onRefresh,
  onNewSession,
  onReconcile,
}: {
  toolReview?: ToolReview;
  progress?: PlanProgress;
  hideModeSwitch?: boolean;
  agentId?: string | null;
  agentName?: string;
  agentGoal?: string;
  agentIcon?: AgentIcon | null;
  runtime?: AgentRuntimeId;
  experienceMode?: boolean;
  state: DataState;
  messages: AgentMessageView[];
  run?: AgentRunView | null;
  sessionId: string;
  mode: 'web' | 'mobile';
  draft: string;
  files?: SessionFileDraft;
  scriptControl?: ScriptModeControl;
  disabled?: boolean;
  submitting?: boolean;
  cancelPending?: boolean;
  disabledReason?: string;
  connectionNotice?: string;
  error?: string;
  onModeChange: (mode: 'web' | 'mobile') => void;
  onDraftChange: (value: string) => void;
  onSend: () => void;
  onSendText?: (text: string) => void;
  onCancel?: () => void;
  onRefresh?: () => void;
  onNewSession?: () => void;
  onReconcile?: () => void;
}) {
  const active =
    run &&
    !['succeeded', 'failed', 'cancelled', 'timed_out', 'unknown'].includes(
      run.status
    );
  const waiting =
    run?.status === 'waiting_tool_confirmation' && run.sessionId === sessionId;
  const blocked =
    disabled || submitting || Boolean(active) || Boolean(onReconcile) || files?.reading;
  const viewport = useRef<HTMLElement>(null);
  const textarea = useRef<HTMLTextAreaElement>(null);
  const follow = useRef(true);
  const [copiedSession, setCopiedSession] = useState(false);

  const hasRealSession =
    Boolean(sessionId) && sessionId !== '发送后创建' && sessionId !== '未创建';

  useEffect(() => {
    const node = textarea.current;
    if (node) {
      node.style.height = 'auto';
      node.style.height = `${Math.min(160, Math.max(44, node.scrollHeight))}px`;
    }
  }, [draft]);

  useEffect(() => {
    const node = viewport.current;
    if (node && follow.current && node.scrollHeight > node.clientHeight) {
      node.scrollTop = node.scrollHeight;
    }
  }, [messages]);

  const submit = (event: FormEvent) => {
    event.preventDefault();
    if (draft.trim() && !blocked) onSend();
  };

  const keyDown = (event: KeyboardEvent<HTMLTextAreaElement>) => {
    if (
      event.key === 'Enter' &&
      !event.shiftKey &&
      !event.nativeEvent.isComposing &&
      event.nativeEvent.keyCode !== 229
    ) {
      event.preventDefault();
      if (draft.trim() && !blocked) onSend();
    }
  };

  const copySession = async () => {
    if (!hasRealSession) return;
    try {
      await navigator.clipboard.writeText(sessionId);
      setCopiedSession(true);
      setTimeout(() => setCopiedSession(false), 1600);
    } catch {
      // Clipboard may be unavailable.
    }
  };

  const pickStarter = (text: string) => {
    onDraftChange(text);
    textarea.current?.focus();
  };

  const showWelcome =
    !run && messages.length === 0 && (state === 'empty' || state === 'ready');

  return (
    <div
      className="as-conversation as-chat-v2"
      data-run-id={run?.id}
      data-session-id={sessionId}
    >
      <div className="as-chat-v2__bar">
        <div className="as-chat-v2__bar-left">
          {!hideModeSwitch && (
            <div className="as-segment" role="group" aria-label="对话视图">
              <button
                type="button"
                className={mode === 'web' ? 'is-active' : ''}
                onClick={() => onModeChange('web')}
              >
                <Monitor aria-hidden="true" />
                网页
              </button>
              <button
                type="button"
                className={mode === 'mobile' ? 'is-active' : ''}
                onClick={() => onModeChange('mobile')}
              >
                <Smartphone aria-hidden="true" />
                手机预览
              </button>
            </div>
          )}

          <div className="as-chat-session-pill">
            <span className="as-chat-session-pill__label">会话</span>
            <code title={hasRealSession ? sessionId : undefined}>
              {hasRealSession ? `${sessionId.slice(0, 12)}…` : '新会话'}
            </code>
            {hasRealSession && (
              <Tooltip content={copiedSession ? '已复制会话 ID' : '复制会话 ID'}>
                <button
                  type="button"
                  className="as-chat-copy-btn"
                  aria-label="复制会话 ID"
                  onClick={() => void copySession()}
                >
                  {copiedSession ? <Check /> : <Copy />}
                </button>
              </Tooltip>
            )}
          </div>

          {run && <AgentStatusBadge status={run.status} />}
        </div>

        <div className="as-chat-v2__bar-right">
          <RuntimeEngineSelector
            compact
            agentId={agentId}
            value={runtime}
            disabled={Boolean(active) || submitting}
            onEngineChanged={() => onNewSession?.()}
          />
          {onRefresh && (
            <Tooltip content="刷新运行状态">
              <button
                className="as-chat-tool-btn"
                type="button"
                aria-label="刷新运行状态"
                onClick={onRefresh}
              >
                <RefreshCw />
              </button>
            </Tooltip>
          )}
          {onNewSession && (
            <button
              className="as-chat-new-btn"
              type="button"
              aria-label="新会话"
              disabled={submitting}
              onClick={onNewSession}
            >
              <MessageSquarePlus />
              <span>新会话</span>
            </button>
          )}
        </div>
      </div>

      <div
        className={`as-conversation__stage as-conversation__stage--${mode} as-chat-v2__stage`}
      >
        <section
          className="as-messages as-chat-v2__messages"
          aria-label="对话消息"
          ref={viewport}
          onScroll={() => {
            const node = viewport.current;
            if (node) {
              follow.current =
                node.scrollHeight - node.clientHeight - node.scrollTop < 80;
            }
          }}
        >
          {state === 'loading' && <AgentSkeleton rows={3} />}
          {state === 'error' && (
            <AgentDataState
              state="error"
              title="会话读取失败"
              description={error || '未能读取持久运行状态。'}
              action={
                onRefresh ? { label: '重新读取', onClick: onRefresh } : undefined
              }
            />
          )}

          {showWelcome && (
            <div className="as-chat-welcome">
              <div className="as-chat-welcome__avatar">
                <AgentAvatar icon={agentIcon ?? undefined} />
              </div>
              <h2>{agentName || (experienceMode ? '开始对话体验' : '开始调试当前应用')}</h2>
              <p>
                {agentGoal?.trim()
                  ? agentGoal
                  : experienceMode
                    ? '当前正在体验已发布的正式版本，输入你的问题或任务即可开始对话。'
                    : '使用当前已保存配置进行实时对话调试，不会影响线上已发布的正式版本。'}
              </p>
              <div className="as-chat-starters" role="group" aria-label="快捷开场白">
                {STARTER_PROMPTS.map((prompt) => (
                  <button
                    key={prompt}
                    type="button"
                    className="as-chat-starter-chip"
                    disabled={blocked}
                    onClick={() => pickStarter(prompt)}
                  >
                    <Sparkles aria-hidden="true" />
                    <span>{prompt}</span>
                  </button>
                ))}
              </div>
            </div>
          )}

          {messages.map((message) => (
            <article
              key={message.id}
              className={`as-message as-message--${message.role}`}
              data-sequence={message.sequence}
            >
              {message.role !== 'user' && (
                <span className="as-message-badge" title={message.memberLabel}>
                  <span className="as-message-avatar">
                    <AgentAvatar icon={message.icon} />
                  </span>
                </span>
              )}
              <div className="as-message__body">
                {message.role === 'assistant' ? (
                  <>
                    <small className="as-message-member-name">
                      {message.memberLabel ?? agentName ?? 'Agent'}
                    </small>
                    <div className="as-message__prose">
                      <A2uiMessage
                        text={message.content}
                        renderMarkdown={(chunk) => (
                          <CitedAnswer
                            text={chunk}
                            citations={message.citations}
                          />
                        )}
                        onAction={(action: A2uiUserAction) => {
                          if (blocked) return;
                          const followUp = formatA2uiUserAction(action);
                          if (onSendText) {
                            onSendText(followUp);
                          } else {
                            onDraftChange(followUp);
                          }
                        }}
                      />
                    </div>
                  </>
                ) : (
                  <>
                    <div className="as-message__user-text">{message.content}</div>
                    {message.deliveryState && (
                      <SubmissionFeedback
                        phase={message.deliveryState}
                        error={message.deliveryMessage}
                      />
                    )}
                  </>
                )}
                <SessionDownloads sessionId={sessionId} runId={message.runId} files={message.files}
                  generated={message.role === 'assistant'}/>
              </div>
            </article>
          ))}

          {run && run.sessionId === sessionId && progress && (
            <div className="as-run-progress" role="status">
              <span>计划 v{progress.revision}</span>
              <progress
                aria-label="计划进度"
                max={progress.total}
                value={progress.completed}
              />
              <span>
                已完成 {progress.completed} / {progress.total} 步
              </span>
            </div>
          )}

          {waiting && mode === 'web' && state !== 'error' && (
            <ToolConfirmationPanel
              scriptAuthorized={!!scriptControl && !experienceMode}
              review={
                toolReview?.sessionId === sessionId &&
                toolReview.runId === run.id
                  ? toolReview
                  : undefined
              }
              cancelling={cancelPending}
              onRefresh={onRefresh}
            />
          )}

          {active && !waiting && (!progress || run.status === 'cancel_requested') && (
            <div className="as-run-progress" role="status">
              <AgentStatusBadge status={run.status} />
              <span>
                {run.status === 'cancel_requested'
                  ? '正在等待执行器确认取消；已发生的操作不会撤销。'
                  : run.status === 'queued'
                    ? '任务已进入队列。'
                    : run.status === 'dispatching'
                      ? '正在连接所选执行底座。'
                      : '正在等待执行器的持久事件与结果。'}
              </span>
            </div>
          )}

          {run && (run.error || run.errorCode || run.status === 'unknown') && (
            <div className="as-run-error" role="alert">
              <div className="as-run-error__head">
                <AlertCircle aria-hidden="true" />
                <strong>
                  {run.status === 'unknown'
                    ? '执行结果未知，请先核对运行记录'
                    : run.error?.code || run.errorCode || '运行未完成'}
                </strong>
              </div>
              <p>
                {run.error?.safeMessage ||
                  run.safeMessage ||
                  '不能确认上游执行结果，系统不会自动重新提交。'}
              </p>
              <div className="as-run-error__meta">
                <code>Run {run.id}</code>
                {run.error?.stage && <small>阶段：{run.error.stage}</small>}
              </div>
            </div>
          )}

          {active && connectionNotice && (
            <p className="as-inline-note" role="status">
              {connectionNotice}
            </p>
          )}
        </section>

        <div className="as-composer-area as-chat-v2__composer-wrap">
          {cancelPending && (
            <p className="as-composer-notice" role="status">
              正在提交取消请求，等待执行服务确认…
            </p>
          )}
          {disabledReason && (
            <p className="as-composer-notice">{disabledReason}</p>
          )}
          {error && state !== 'error' && (
            <p className="as-composer-notice as-error" role="alert">
              {error}
            </p>
          )}
          {onReconcile && (
            <div className="as-composer-notice">
              <button
                type="button"
                className="as-button"
                disabled={submitting}
                onClick={onReconcile}
              >
                核对本次提交
              </button>
              <span>只读取运行记录，不重新派发。</span>
            </div>
          )}

          <form className="as-chat-composer" onSubmit={submit}>
            <SessionFileNotice draft={files} disabled={blocked}/>
            <textarea
              ref={textarea}
              value={draft}
              rows={1}
              placeholder={
                agentName ? `给「${agentName}」发送消息…` : '给 Agent 发送消息…'
              }
              aria-label="给 Agent 发送消息"
              onKeyDown={keyDown}
              onChange={(event) => onDraftChange(event.target.value)}
            />
            <div className="as-chat-composer__foot">
              <SessionFilePicker draft={files} disabled={blocked}/>
              {scriptControl && !experienceMode && mode === 'web' &&
                <ScriptModePicker control={scriptControl} disabled={blocked}/>}
              <span className="as-chat-composer__hint">
                Enter 发送 · Shift + Enter 换行
              </span>
              {active && onCancel ? (
                <button
                  type="button"
                  className="as-chat-send-btn as-chat-send-btn--stop"
                  aria-label="请求取消运行"
                  aria-busy={cancelPending}
                  disabled={cancelPending || run.status === 'cancel_requested'}
                  onClick={onCancel}
                >
                  <Square aria-hidden="true" />
                </button>
              ) : (
                <button
                  type="submit"
                  className="as-chat-send-btn"
                  aria-label="发送消息"
                  disabled={blocked || !draft.trim()}
                >
                  <ArrowUp aria-hidden="true" />
                </button>
              )}
            </div>
          </form>
        </div>
      </div>
    </div>
  );
}
