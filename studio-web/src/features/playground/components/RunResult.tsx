import { useState } from 'react';
import {
  Copy,
  Download,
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
  MarkdownMessage,
  Textarea,
} from '@/shared/ui';
import { AssetResults, StructuredResult } from './AssetResults';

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
      <span className="side-tag">{run.side}</span>
      <strong>{run.snapshot.model}</strong>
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
      <span className="run-metrics">
        {reconnecting ? '连接中断，正在恢复…' : statusLabels[run.status]} ·
        Token {formatUsage(run.usage?.totalTokens)}
        {run.usage?.totalSource === 'derived' ? '（推导）' : ''}
      </span>
    </div>
  );

  const assets = (
    <AssetResults
      assets={run.artifacts ?? []}
      notify={notify}
      refresh={refreshAssets}
    />
  );

  if (presentation === 'image') {
    return (
      <article
        className="media-result media-image-result"
        data-testid={`run-${run.id}`}
        data-side={run.side}
        data-status={run.status}
      >
        {header}
        <div className="image-canvas">
          {assets}
          {isActive(run.status) && (
            <p className="muted generating">
              <span className="pulse-dot" />
              正在生成图像…
            </p>
          )}
          {!isActive(run.status) && !run.artifacts?.length && (
            <p className="hint">本次运行没有可预览的图像。</p>
          )}
        </div>
        <ErrorMessage message={run.error} />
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
            ) : (
              <p className="hint">
                {isActive(run.status)
                  ? '正在识别音频…'
                  : '本次运行没有返回转写文本。'}
              </p>
            )}
          </div>
        ) : (
          <div className="audio-preview">
            <span>音频输出</span>
            {assets}
            {isActive(run.status) && (
              <p className="muted generating">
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

  if (presentation === 'video') {
    return (
      <article
        className="media-result media-video-result"
        data-testid={`run-${run.id}`}
        data-side={run.side}
        data-status={run.status}
      >
        {header}
        <div className="video-canvas">
          {run.artifacts?.length ? (
            assets
          ) : (
            <div className="video-placeholder">
              <span>
                {isActive(run.status) ? '正在生成视频…' : '暂无视频预览'}
              </span>
              <p>任务状态会持续更新，完成归档后可播放和拖动。</p>
            </div>
          )}
        </div>
        <ErrorMessage message={run.error} />
        {recovery}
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
        {run.text ? (
          <MarkdownMessage text={run.text} />
        ) : isActive(run.status) ? (
          <p className="muted generating">
            <span className="pulse-dot" />
            正在等待模型响应…
          </p>
        ) : !resultOnly && !run.artifacts?.length ? (
          <p className="hint">本次运行未返回文本。</p>
        ) : null}
        {resultOnly && <StructuredResult run={run} />} {assets}
        <ErrorMessage message={run.error} />
      </div>
      {recovery}
      {actions}
    </article>
  );
}
