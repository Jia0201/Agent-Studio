import { publicationErrorText } from '@/features/agents/creation/executionErrors';
import { useRef, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import {
  AlertCircle,
  CheckCircle2,
  Clock,
  GitCompareArrows,
  History,
  Pencil,
  Rocket,
  RotateCcw,
} from 'lucide-react';
import {
  Button,
  Dialog,
  DialogContent,
  DialogDescription,
  DialogTitle,
  Select,
} from '@/shared/ui';
import { api, type Actor } from '@/shared/api/client';
import { clientUuid } from '@/shared/lib/uuid';
import type { AgentDraftDefinition } from '@/features/agents/types';
import { applicationIcon, memberIcon } from '../creation/draftSettings';
import { AgentAvatar } from './AgentIconPicker';
import { NameText } from '@/shared/ui/NameText';
import { teamTemplateLabels } from '@/features/agents/lib/orchestrationLayout';
import { PublishedApiGuide } from './PublishedApiGuide';
import './release-tabs.css';

export type ReleaseTab = 'publish' | 'api' | 'history' | 'compare';

type Version = {
  id: string;
  version: number;
  createdAt: string;
  definition: Record<string, unknown>;
};
type Release = { id: string; version: number; createdAt: string };
type Pointer = {
  id: string;
  revision: number;
  releaseId: string;
  previousReleaseId: string | null;
  publishedVersion?: number;
  configurationRevision?: number;
};

const uuid = /^[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}$/;

function externalChatUrl(path: string | undefined, applicationId: string, workspaceId?: string) {
  // Older platforms omit the route until the first deployment. Only use the authenticated scope.
  if (path === undefined && workspaceId && uuid.test(workspaceId) && uuid.test(applicationId)) {
    path = `/agent/chat_stream/${workspaceId}/${applicationId}`;
  }
  if (!path) return '';
  try {
    const url = new URL(path, window.location.origin);
    if (url.origin !== window.location.origin || url.username || url.password ||
        url.search || url.hash || url.pathname !== path ||
        !/^\/agent\/chat_stream\/[^/]+\/[^/]+$/.test(path) ||
        !path.endsWith('/' + applicationId)) return '';
    return url.href;
  } catch {
    return '';
  }
}

export function ReleaseWorkspace({
  tab,
  applicationId,
  revision,
  dirty,
  savedDraft: configuration,
  applicationName,
  savedAt,
  onEdit,
}: {
  tab: ReleaseTab;
  applicationId: string;
  revision: number;
  dirty: boolean;
  savedDraft: AgentDraftDefinition | null;
  applicationName: string;
  savedAt?: string;
  onEdit: () => void;
}) {
  const client = useQueryClient();
  const versions = useQuery({
    queryKey: ['agent-versions', applicationId],
    enabled: tab === 'compare',
    queryFn: () =>
      api<{ items: Version[] }>(`/agent-applications/${applicationId}/versions`),
  });
  const releases = useQuery({
    queryKey: ['agent-releases', applicationId],
    enabled: tab !== 'compare',
    queryFn: () =>
      api<{
        items: Release[];
        deployment: Pointer | null;
        streamPath?: string;
        channels?: { web: boolean; mobile: boolean; external: boolean };
      }>(`/agent-applications/${applicationId}/releases`),
  });
  const publishAttempt = useRef<
    { fingerprint: string; key: string } | undefined
  >(undefined);
  const [notice, setNotice] = useState('');
  const [busy, setBusy] = useState(false);
  const [publishError, setPublishError] = useState('');
  const [comparison, setComparison] = useState('');
  const [rollback, setRollback] = useState<{
    id: string;
    version?: number;
    key: string;
    error?: string;
  }>();

  const pointer = releases.data?.deployment;
  const pending =
    dirty || !pointer || pointer.configurationRevision !== revision;
  const currentRelease = releases.data?.items.find(
    (item) => item.id === pointer?.releaseId
  );
  const previousRelease = releases.data?.items.find(
    (item) => item.id === pointer?.previousReleaseId
  );
  const activeVersionNumber =
    pointer?.publishedVersion ?? currentRelease?.version;

  const refresh = async () => {
    await Promise.all(
      [
        ['agent-versions', applicationId],
        ['agent-releases', applicationId],
        ['agent-debug-sessions', applicationId],
        ['agent-runs', applicationId],
        ['agent-application', applicationId],
        ['agent-applications'],
        ['studio-overview'],
        ['studio-gallery'],
      ].map((queryKey) => client.invalidateQueries({ queryKey }))
    );
  };

  const publish = async () => {
    if (busy || releases.isPending || releases.isError) return;
    setBusy(true);
    setPublishError('');
    setNotice('');
    try {
      if (dirty) {
        setPublishError('请先返回编排保存修改，再发布版本。');
        return;
      }
      const expectedRevision = revision;
      if (expectedRevision === null) return;
      const body = {
        expectedRevision,
        expectedDeploymentRevision: pointer?.revision ?? 0,
      };
      const fingerprint = JSON.stringify(body);
      if (publishAttempt.current?.fingerprint !== fingerprint) {
        publishAttempt.current = { fingerprint, key: clientUuid() };
      }
      const result = await api<{ release?: { version?: number } }>(
        `/agent-applications/${applicationId}/publish`,
        {
          method: 'POST',
          headers: { 'Idempotency-Key': publishAttempt.current.key },
          body: JSON.stringify(body),
        }
      );
      setNotice(
        `发布成功${result.release?.version ? ` · v${result.release.version}` : ''}`
      );
      publishAttempt.current = undefined;
      await refresh();
    } catch (cause) {
      setPublishError(publicationErrorText(cause, 'publish'));
    } finally {
      setBusy(false);
    }
  };

  const confirmRollback = async () => {
    if (!rollback || !pointer || busy || releases.isError) return;
    setBusy(true);
    setRollback({ ...rollback, error: undefined });
    setPublishError('');
    setNotice('');
    try {
      await api(`/agent-deployments/${pointer.id}/rollback`, {
        method: 'POST',
        headers: { 'Idempotency-Key': rollback.key },
        body: JSON.stringify({
          releaseId: rollback.id,
          expectedRevision: pointer.revision,
        }),
      });
      setNotice(
        `已回退${rollback.version ? `到 v${rollback.version}` : '到上一正式版'}，当前运行和未发布的编辑内容保持不变。`
      );
      setRollback(undefined);
      await refresh();
    } catch (cause) {
      setRollback({ ...rollback, error: publicationErrorText(cause, 'rollback') });
    } finally {
      setBusy(false);
    }
  };

  const streamUrl = tab === 'api' && releases.data?.channels?.external
    ? externalChatUrl(releases.data.streamPath, applicationId,
        pointer === null ? client.getQueryData<Actor>(['actor'])?.workspaceId : undefined)
    : '';
  const history = releases.data?.items ?? [];
  const [latest, ...previous] = versions.data?.items ?? [];
  const base = previous.find((version) => version.id === comparison) ?? previous[0];
  const activeQuery = tab === 'compare' ? versions : releases;

  const statusTone = pending ? 'warn' : 'live';
  const statusLabel = dirty
    ? '草稿有未保存修改'
    : !pointer
      ? '尚未发布'
      : pending
        ? '已保存 · 待发布新版'
        : `已发布 v${activeVersionNumber ?? '—'}`;

  return (
    <section key={tab} className="as-release-page as-release-v2 as-release-tabs">
      {notice && (
        <div role="status" className="as-release-banner as-release-banner--ok">
          <CheckCircle2 />
          <span>{notice}</span>
        </div>
      )}
      {(activeQuery.error || (tab === 'publish' && publishError)) && (
        <div role="alert" className="as-release-banner as-release-banner--err">
          <AlertCircle />
          <span>{activeQuery.error ? publicationErrorText(activeQuery.error, 'read') : publishError}</span>
          {activeQuery.isError ? (
            <Button size="sm" disabled={busy} onClick={() => void activeQuery.refetch()}>
              重新加载
            </Button>
          ) : (
            <Button size="sm" disabled={busy || activeQuery.isFetching} onClick={() => {
              setPublishError('');
              void refresh();
            }}>
              重新读取版本
            </Button>
          )}
        </div>
      )}

      {activeQuery.isPending && (
        <div className="as-release-empty-box" role="status">
          <p>正在读取正式版本…</p>
        </div>
      )}

      {tab === 'publish' && releases.isSuccess && (
        <>
          <div className="as-release-bar">
            <div className="as-release-bar__status">
              <span className={`as-release-pill as-release-pill--${statusTone}`}>
                {statusLabel}
              </span>
              {dirty && <span className="as-release-bar__hint">请先返回编排保存修改。</span>}
            </div>
            <div className="as-release-bar__actions">
              <Button variant="outline" disabled={busy} onClick={onEdit}>
                <Pencil />
                返回编排
              </Button>
              <Button
                variant="default"
                loading={busy}
                loadingLabel="处理中…"
                disabled={busy || dirty}
                onClick={() => void publish()}
              >
                <Rocket />
                发布智能体
              </Button>
            </div>
          </div>

          <div className="as-release-overview">
            {configuration && (
              <section
                className="as-release-card"
                aria-label="当前智能体配置"
              >
                <header className="as-release-card__head">
                  <div className="as-release-identity">
                    <span className="as-member-avatar">
                      <AgentAvatar icon={applicationIcon(configuration)} />
                    </span>
                    <div>
                      <h3>
                        <NameText name={applicationName} />
                      </h3>
                      <p>当前已保存配置</p>
                    </div>
                  </div>
                  <span
                    className={`as-release-pill as-release-pill--${
                      dirty || pending ? 'warn' : 'live'
                    }`}
                  >
                    {dirty
                      ? '未保存'
                      : pending
                        ? '待发布'
                        : '与正式版一致'}
                  </span>
                </header>

                <div className="as-release-card__body">
                  <div className="as-release-facts">
                    <span>
                      {configuration.execution?.collaboration === 'teams'
                        ? 'AI Teams'
                        : teamTemplateLabels[configuration.templateKey]}
                    </span>
                    {configuration.execution && (
                      <span>
                        {configuration.execution.mode === 'plan'
                          ? '计划执行'
                          : '自主执行'}
                      </span>
                    )}
                    <span>{configuration.members.length} 个成员</span>
                    {savedAt && (
                      <span className="as-release-fact-time">
                        <Clock />
                        保存于 {new Date(savedAt).toLocaleString('zh-CN')}
                      </span>
                    )}
                  </div>

                  <div className="as-release-members">
                    {configuration.members.map((member) => (
                      <span key={member.key} className="as-release-member-chip">
                        <span className="as-member-avatar">
                          <AgentAvatar icon={memberIcon(configuration, member)} />
                        </span>
                        <NameText name={member.name} />
                      </span>
                    ))}
                  </div>
                </div>
              </section>
            )}

            <section className="as-release-card" aria-label="当前正式版">
              <header className="as-release-card__head">
                <div className="as-release-card__title">
                  <Rocket />
                  <h3>当前正式版本</h3>
                </div>
                {pointer ? (
                  <span className="as-release-pill as-release-pill--live">
                    v{activeVersionNumber ?? '—'} · 已发布
                  </span>
                ) : (
                  <span className="as-release-pill as-release-pill--idle">
                    未发布
                  </span>
                )}
              </header>

              <div className="as-release-card__body">
                {pointer ? (
                  <>
                    <div className="as-release-live-meta">
                      <div>
                        <small>线上生效版本</small>
                        <strong>v{activeVersionNumber ?? '—'}</strong>
                      </div>
                      <div>
                        <small>发布时间</small>
                        <span>
                          {currentRelease?.createdAt
                            ? new Date(currentRelease.createdAt).toLocaleString(
                                'zh-CN'
                              )
                            : '—'}
                        </span>
                      </div>
                    </div>

                    <div className="as-release-card__actions">
                      <Button
                        variant="outline"
                        disabled={busy || !pointer.previousReleaseId}
                        onClick={() =>
                          setRollback({
                            id: pointer.previousReleaseId!,
                            version: previousRelease?.version,
                            key: clientUuid(),
                          })
                        }
                      >
                        <RotateCcw />
                        回退上一版本
                      </Button>
                    </div>

                    {!pointer.previousReleaseId && (
                      <p className="as-release-note">
                        当前是首个正式版，暂无可回退的历史版本。
                      </p>
                    )}
                  </>
                ) : (
                  <div className="as-release-empty-box">
                    <p>尚未发布任何正式版本。</p>
                    <small>
                      首次发布成功后将生成 v1。
                    </small>
                  </div>
                )}
              </div>
            </section>
          </div>
        </>
      )}

      {tab === 'api' && releases.isSuccess && (
        streamUrl ? (
          <PublishedApiGuide streamUrl={streamUrl} published={!!pointer} />
        ) : (
          <div className="as-release-empty-box">
            {releases.data.channels?.external ? <>
              <p>未获取到有效的开放接口地址。</p>
              <Button size="sm" disabled={busy || releases.isFetching} onClick={() => void releases.refetch()}>
                重新读取地址
              </Button>
            </> : <p>当前未启用开放接口。</p>}
          </div>
        )
      )}

      {tab === 'history' && releases.isSuccess && (
        <section className="as-release-card" aria-label="正式版本记录">
          <header className="as-release-card__head">
            <div className="as-release-card__title">
              <History />
              <h3>正式版本记录</h3>
            </div>
            {history.length > 0 && (
              <span className="as-builder-badge">
                共 {history.length} 个版本
              </span>
            )}
          </header>

          {history.length ? (
            <div className="as-release-table-wrap">
              <table className="as-release-table">
                <thead>
                  <tr>
                    <th>智能体版本</th>
                    <th>发布时间</th>
                    <th>状态</th>
                    <th className="as-release-table__actions-col">操作</th>
                  </tr>
                </thead>
                <tbody>
                  {history.map((version) => {
                    const isCurrent = version.id === pointer?.releaseId;
                    return (
                      <tr
                        key={version.id}
                        className={isCurrent ? 'is-current' : undefined}
                      >
                        <td>
                          <span className="as-release-ver-code">
                            v{version.version}
                          </span>
                        </td>
                        <td className="as-release-time-cell">
                          {version.createdAt ? new Date(version.createdAt).toLocaleString('zh-CN') : '—'}
                        </td>
                        <td>
                          <span
                            className={`as-release-pill as-release-pill--${
                              isCurrent ? 'live' : 'idle'
                            }`}
                          >
                            {isCurrent ? '当前使用' : '历史正式版'}
                          </span>
                        </td>
                        <td className="as-release-table__actions-col">
                          <Button
                            size="sm"
                            variant={isCurrent ? 'ghost' : 'outline'}
                            disabled={busy || isCurrent || !pointer}
                            onClick={() =>
                              setRollback({
                                id: version.id,
                                version: version.version,
                                key: clientUuid(),
                              })
                            }
                          >
                            {isCurrent ? (
                              '当前生效'
                            ) : (
                              <>
                                <RotateCcw />
                                回退到 v{version.version}
                              </>
                            )}
                          </Button>
                        </td>
                      </tr>
                    );
                  })}
                </tbody>
              </table>
            </div>
          ) : (
            <div className="as-release-empty-box">
              <p>暂无正式版本记录</p>
              <small>发布成功后，正式版本将按 v1、v2… 顺序归档。</small>
            </div>
          )}
        </section>
      )}

      {tab === 'compare' && versions.isSuccess && (
        <section className="as-release-card" aria-label="版本配置对比">
          <header className="as-release-card__head">
            <div className="as-release-card__title">
              <GitCompareArrows />
              <h3>与最新正式版对比</h3>
            </div>
            {base && (
              <div className="as-release-diff-picker">
                <Select
                  aria-label="版本差异基线"
                  value={base.id}
                  onValueChange={setComparison}
                >
                  {previous.map((version) => (
                    <option key={version.id} value={version.id}>
                      对比历史版本 v{version.version}
                    </option>
                  ))}
                </Select>
              </div>
            )}
          </header>
          {base && latest ? (
            <div className="as-release-card__body">
              <div className="as-version-diff">
                <div className="as-diff-pane">
                  <div className="as-diff-pane__head">
                    <strong>历史版本 v{base.version}</strong>
                    <span>
                      {new Date(base.createdAt).toLocaleString('zh-CN')}
                    </span>
                  </div>
                  <pre className="as-code">
                    {JSON.stringify(base.definition, null, 2)}
                  </pre>
                </div>
                <div className="as-diff-pane">
                  <div className="as-diff-pane__head">
                    <strong>最新版本 v{latest.version}</strong>
                    <span>
                      {new Date(latest.createdAt).toLocaleString('zh-CN')}
                    </span>
                  </div>
                  <pre className="as-code">
                    {JSON.stringify(latest.definition, null, 2)}
                  </pre>
                </div>
              </div>
            </div>
          ) : (
            <div className="as-release-empty-box as-release-empty-box--compact">
              <p>至少发布两个正式版本后才能对比配置。</p>
            </div>
          )}
        </section>
      )}

      <Dialog
        open={!!rollback}
        onOpenChange={(open) => {
          if (!open && !busy) setRollback(undefined);
        }}
      >
        <DialogContent className="studio-confirm-dialog">
          <DialogTitle>
            回退{rollback?.version ? `到 v${rollback.version}` : '上一版本'}？
          </DialogTitle>
          <DialogDescription>
            将线上运行版本直接切换到之前发布的正式版，不产生新版本号。正在运行的请求、历史记录和未发布的编辑草稿保持不变。
          </DialogDescription>
          {rollback?.error && (
            <p role="alert" className="form-error">
              {rollback.error}
            </p>
          )}
          <div className="dialog-actions">
            <Button disabled={busy} onClick={() => setRollback(undefined)}>
              取消
            </Button>
            <Button
              variant="default"
              loading={busy}
              loadingLabel="处理中…"
              onClick={() => void confirmRollback()}
            >
              确认回退
            </Button>
          </div>
        </DialogContent>
      </Dialog>
    </section>
  );
}
