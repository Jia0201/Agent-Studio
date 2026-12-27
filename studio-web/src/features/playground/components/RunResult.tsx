import { useState } from 'react';
import {
  Copy,
  Download,
  LoaderCircle,
  RotateCcw,
  SlidersHorizontal,
  Square,
} from 'lucide-react';
import {
  isActive,
  statusLabels,
  type RunView,
} from '@agent-studio/contracts/legacy/index';
import {
  api,
  downloadJson,
  errorText,
  formatUsage,
  post,
  pretty,
} from '@/shared/api/client';
import { ENABLE_VECTOR, isVectorOperation } from '@/shared/config/features';
import {
  Button,
  ErrorMessage,
  Field,
  Input,
  Textarea,
} from '@/shared/ui';
import { AssetResults, StructuredResult } from './AssetResults';
import { ChatReply } from './ChatReply';

export function RunResult({
  run,
  notify,
  update,
  debug,
  reconnecting,
  isAdmin,
  presentation = 'conversation',
}: {
  run: RunView;
  notify: (message: string) => void;
  update: (runs: RunView[]) => void;
  debug: (run: RunView) => void;
  reconnecting: boolean;
  isAdmin: boolean;
  presentation?: 'conversation' | 'image' | 'audio' | 'video';
}) {
  const [busy, setBusy] = useState(false);
  const [jobId, setJobId] = useState('');
  const [ownershipConfirmed, setOwnershipConfirmed] = useState(false);
  const [ownershipEvidence, setOwnershipEvidence] = useState('');

  const action = async (kind: 'retry' | 'cancel' | 'reconcile') => {
    setBusy(true);
    try {
      if (kind === 'retry') {
        update([await post<RunView>(`/runs/${run.id}/retry`)]);
      } else {
        await post(
          `/runs/${run.id}/${kind}`,
          kind === 'reconcile'
            ? { providerJobId: jobId, ownershipConfirmed, ownershipEvidence }
            : {}
        );
        update([await api<RunView>(`/runs/${run.id}`)]);
      }
    } catch (error) {
      notify(errorText(error));
    } finally {
      setBusy(false);
    }
  };

  const resultOnly =
    !run.text &&
    run.result !== null &&
    run.snapshot.operation !== 'image' &&
    run.snapshot.operation !== 'image-edit';

  const refreshAssets = () => {
    void api<RunView>(`/runs/${run.id}`)
      .then((value) => update([value]))
      .catch((error) => notify(errorText(error)));
  };

  const header = (
    <div className="answer-head">
      <strong title={run.snapshot.model}>{run.snapshot.model}</strong>
      <span className="hint">v{run.snapshot.deploymentVersion}</span>
      {run.snapshot.protocol === 'mock' && <span className="badge">Mock</span>}
      <span className="spacer" />
      <Button
        size="icon"
        variant="ghost"
        aria-label={`查看 ${run.side} 调试`}
        onClick={() => debug(run)}
      >
        <SlidersHorizontal />
      </Button>
    </div>
  );

  const recovery =
    run.snapshot.operation === 'video' &&
    ['submitting_unknown', 'interrupted'].includes(run.status) &&
    (isAdmin ? (
      <div className="reconcile-form">
        <Field label="厂商任务 ID">
          <Input
            value={jobId}
            maxLength={200}
            pattern="[a-zA-Z0-9_-]+"
            onChange={(event) => setJobId(event.target.value)}
            placeholder="填入已提交的任务 ID"
          />
        </Field>
        <Field
          label="归属核对依据"
          hint="10–500 字，填写上游 requestId 或归属依据，请勿填写密钥。"
        >
          <Textarea
            aria-label="归属核对依据"
            value={ownershipEvidence}
            minLength={10}
            maxLength={500}
            rows={3}
            onChange={(event) => setOwnershipEvidence(event.target.value)}
          />
        </Field>
        <label className="checkbox-line">
          <input
            type="checkbox"
            checked={ownershipConfirmed}
            onChange={(event) => setOwnershipConfirmed(event.target.checked)}
          />
          已核对该任务属于当前用户的此次运行
        </label>
        <Button
          disabled={
            !/^[a-zA-Z0-9_-]+$/.test(jobId) ||
            !ownershipConfirmed ||
            ownershipEvidence.trim().length < 10 ||
            busy
          }
          onClick={() => void action('reconcile')}
        >
          关联厂商任务
        </Button>
        <p className="hint">只恢复状态查询，不重新提交视频生成。</p>
      </div>
    ) : (
      <p className="inline-note">请管理员核对任务归属后恢复查询。</p>
    ));

  const visualMedia = presentation === 'image' || presentation === 'video';
  const active = isActive(run.status);
  const showMetrics = !active || (!visualMedia && (reconnecting || Boolean(run.text)));
  const actions = (
    <div className="answer-actions">
      <Button
        size="icon"
        variant="ghost"
        aria-label={`复制 ${run.side} 回复`}
        disabled={!run.text && run.result === null}
        onClick={() => {
          void navigator.clipboard
            .writeText(run.text || pretty(run.result))
            .then(() => notify('已复制回复'))
            .catch(() => notify('浏览器未允许复制，请选中文本复制'));
        }}
      >
        <Copy />
      </Button>
      {isActive(run.status) ? (
        <Button
          variant="ghost"
          size="sm"
          aria-label={`停止 ${run.side}`}
          disabled={
            busy ||
            run.status === 'cancel_requested' ||
            (run.snapshot.operation === 'video' &&
              run.status !== 'queued' &&
              (!run.snapshot.capabilities.cancel ||
                !run.snapshot.endpoint?.cancelUrlTemplate))
          }
          onClick={() => void action('cancel')}
        >
          <Square />
          停止
        </Button>
      ) : (
        <Button
          variant="ghost"
          size="sm"
          aria-label={`使用原参数重试 ${run.side}`}
          disabled={
            busy ||
            run.status === 'submitting_unknown' ||
            (!ENABLE_VECTOR && isVectorOperation(run.snapshot.operation))
          }
          onClick={() => void action('retry')}
        >
          <RotateCcw />
          {!ENABLE_VECTOR && isVectorOperation(run.snapshot.operation)
            ? '当前版本暂未开放向量实验'
            : '重试原运行'}
        </Button>
      )}
      <Button
        size="icon"
        variant="ghost"
        aria-label={`导出 ${run.side} 运行`}
        onClick={() => downloadJson(`运行-${run.id}.json`, run)}
      >
        <Download />
      </Button>
      {showMetrics && <span className="run-metrics">
        {reconnecting ? '连接中断，正在恢复…' : statusLabels[run.status]}
        {run.usage?.totalTokens != null && <> · Token {formatUsage(run.usage.totalTokens)}
          {run.usage.totalSource === 'derived' && '（推导）'}</>}
      </span>}
    </div>
  );

  const assets = (
    <AssetResults
      assets={run.artifacts ?? []}
      notify={notify}
      refresh={refreshAssets}
    />
  );

  if (visualMedia) {
    const label = presentation === 'image' ? '图像' : '视频';
    const progress = reconnecting ? '连接中断，正在恢复…'
      : run.status === 'cancel_requested' || run.status === 'queued' ? statusLabels[run.status]
      : `正在生成${label}…`;
    return (
      <article
        className={`media-result media-${presentation}-result`}
        data-testid={`run-${run.id}`}
        data-side={run.side}
        data-status={run.status}
      >
        {header}
        <div className="media-preview">
          {Boolean(run.artifacts?.length) && assets}
          {active && <div className="media-progress" role="status">
            <LoaderCircle aria-hidden="true" />{progress}
          </div>}
          {!active && run.error && <ErrorMessage message={run.error} />}
          {!active && !run.error && !run.artifacts?.length && run.status === 'succeeded' &&
            <p className="hint">暂无可预览{label}</p>}
        </div>
        {recovery}
        {actions}
      </article>
    );
  }

  if (presentation === 'audio') {
    return (
      <article
        className="media-result media-audio-result"
        data-testid={`run-${run.id}`}
        data-side={run.side}
        data-status={run.status}
      >
        {header}
        {run.snapshot.operation === 'asr' ? (
          <div className="transcript-panel">
            <span>转写文本</span>
            {run.text ? (
              <div className="message-text">{run.text}</div>
            ) : !run.error && (active ? (
              <p className="muted generating" role="status">
                <span className="pulse-dot" />正在识别音频…
              </p>
            ) : <p className="hint">无转写文本</p>)}
          </div>
        ) : (
          <div className="audio-preview">
            <span>音频输出</span>
            {assets}
            {isActive(run.status) && (
              <p className="muted generating" role="status">
                <span className="pulse-dot" />
                正在合成语音…
              </p>
            )}
          </div>
        )}
        <ErrorMessage message={run.error} />
        {actions}
      </article>
    );
  }

  return (
    <article
      className="answer"
      data-testid={`run-${run.id}`}
      data-side={run.side}
      data-status={run.status}
    >
      {header}
      <div className="answer-body">
        <ChatReply key={run.attemptId} run={run} />
        {!run.text && (active ? (
          <p className="muted generating">
            <span className="pulse-dot" />
            正在等待模型响应…
          </p>
        ) : !run.error && !resultOnly && !run.artifacts?.length ? (
          <p className="hint">无文本回复</p>
        ) : null)}
        {resultOnly && <StructuredResult run={run} />} {assets}
        <ErrorMessage message={run.error} />
      </div>
      {recovery}
      {actions}
    </article>
  );
}
