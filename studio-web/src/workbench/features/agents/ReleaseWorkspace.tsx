import { useRef, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { Dialog, DialogContent, DialogDescription, DialogTitle, Select } from '../../../workbench-ui';
import { api, errorText } from '../../api';
import { clientUuid } from '../../uuid';
import type { AgentDraftDefinition } from './types';
import { AgentAvatar } from './AgentIconPicker';
import { NameText } from '../../NameText';
import { teamTemplateLabels } from './orchestrationLayout';

type Version = { id: string; version: number; releaseId: string; createdAt: string; definition: Record<string, unknown> };
type Release = { id: string; applicationVersionId: string; version: number };
type Pointer = { id: string; revision: number; releaseId: string; previousReleaseId: string | null; publishedVersion?: number; configurationRevision?: number };

export function ReleaseWorkspace({ applicationId, revision, dirty, savedDraft: configuration, applicationName, savedAt, onEdit, onSave, onExperience }: {
  applicationId: string; revision: number; dirty: boolean; savedDraft: AgentDraftDefinition | null; applicationName: string; savedAt?: string;
  onEdit: () => void; onSave: () => Promise<number | null>; onExperience: (deploymentId: string) => void;
}) {
  const client = useQueryClient();
  const versions = useQuery({ queryKey: ['agent-versions', applicationId], queryFn: () => api<{ items: Version[] }>(`/agent-applications/${applicationId}/versions`) });
  const releases = useQuery({ queryKey: ['agent-releases', applicationId], queryFn: () => api<{ items: Release[]; deployment: Pointer | null; streamPath?: string; channels?: { web: boolean; mobile: boolean; external: boolean } }>(`/agent-applications/${applicationId}/releases`) });
  const publishAttempt = useRef<{ fingerprint: string; key: string } | undefined>(undefined);
  const [notice, setNotice] = useState(''), [busy, setBusy] = useState(false), [error, setError] = useState(''), [comparison, setComparison] = useState('');
  const [rollback, setRollback] = useState<{ id: string; version?: number; key: string }>();
  const pointer = releases.data?.deployment;
  const pending = dirty || !pointer || pointer.configurationRevision !== revision;
  const currentRelease = releases.data?.items.find(item => item.id === pointer?.releaseId);
  const currentVersion = versions.data?.items.find(item => item.id === currentRelease?.applicationVersionId);
  const previousRelease = releases.data?.items.find(item => item.id === pointer?.previousReleaseId);
  const refresh = async () => {
    await Promise.all([['agent-versions', applicationId], ['agent-releases', applicationId], ['agent-application', applicationId], ['agent-applications'], ['studio-overview'], ['studio-gallery']].map(queryKey => client.invalidateQueries({ queryKey })));
  };
  const publish = async () => {
    if (busy || releases.isPending || releases.isError) return;
    setBusy(true); setError(''); setNotice('');
    try {
      if(dirty){setError('请先返回编排保存修改，再发布版本。');return;}
      const expectedRevision = revision;
      if (expectedRevision === null) return;
      const body = { expectedRevision, expectedDeploymentRevision: pointer?.revision ?? 0 }, fingerprint = JSON.stringify(body);
      if (publishAttempt.current?.fingerprint !== fingerprint) publishAttempt.current = { fingerprint, key: clientUuid() };
      const result = await api<{ release?: { version?: number } }>(`/agent-applications/${applicationId}/publish`, { method: 'POST', headers: { 'Idempotency-Key': publishAttempt.current.key }, body: JSON.stringify(body) });
      setNotice(`发布成功${result.release?.version ? ` · v${result.release.version}` : ''}`);
      publishAttempt.current = undefined; await refresh();
    } catch (cause) { setError(errorText(cause)); } finally { setBusy(false); }
  };
  const confirmRollback = async () => {
    if (!rollback || !pointer || busy) return;
    setBusy(true); setError(''); setNotice('');
    try {
      await api(`/agent-deployments/${pointer.id}/rollback`, { method: 'POST', headers: { 'Idempotency-Key': rollback.key }, body: JSON.stringify({ releaseId: rollback.id, expectedRevision: pointer.revision }) });
      setNotice(`已回退${rollback.version ? `到 v${rollback.version}` : '到上一正式版'}，当前运行和未发布的编辑内容保持不变。`);
      setRollback(undefined); await refresh();
    } catch (cause) { setError(errorText(cause)); } finally { setBusy(false); }
  };
  const streamUrl = releases.data?.channels?.external && releases.data?.streamPath ? new URL(releases.data.streamPath, window.location.origin).href : '';
  const base = versions.data?.items.find(version => version.id === comparison);
  const latest = versions.data?.items[0];
  return <section className="as-release-page">
    <div className="as-toolbar"><strong>版本</strong><span className="as-toolbar__count">{pending ? '等待发布' : `已发布 v${pointer?.publishedVersion ?? currentVersion?.version ?? '—'}`}</span><button type="button" className="as-button" disabled={busy} onClick={() => void refresh()}>刷新</button><button type="button" className="as-button as-button--primary" disabled={busy || dirty || releases.isPending || releases.isError} onClick={() => void publish()}>{busy ? '处理中…' : '发布智能体'}</button></div>
    {notice && <p role="status" className="as-inline-note">{notice}</p>}
    {(error || versions.error || releases.error) && <p className="as-run-error" role="alert">{error || errorText(versions.error ?? releases.error)}</p>}
    {configuration && <section className="as-saved-draft as-panel" aria-label="当前智能体配置">
      <header><div className="as-saved-draft__identity"><span className="as-member-avatar"><AgentAvatar icon={configuration.kind === 'single' ? configuration.members[0]?.icon : configuration.icon}/></span><div><strong><NameText name={applicationName}/></strong><p className="as-muted">当前已保存配置</p></div></div><span className="as-status">{dirty ? '未保存 · 等待发布' : pending ? '已保存 · 等待发布' : '与当前正式版一致'}</span></header>
      <div className="as-panel-body"><div className="as-saved-draft__facts"><span>{teamTemplateLabels[configuration.templateKey]}</span><span>{configuration.members.length} 个成员</span>{savedAt && <span>上次保存于 {new Date(savedAt).toLocaleString('zh-CN')}</span>}</div><div className="as-saved-draft__members">{configuration.members.map(member => <span key={member.key}><span className="as-member-avatar"><AgentAvatar icon={member.icon}/></span><NameText name={member.name}/></span>)}</div>
        <div className="as-saved-draft__next"><p>{pending ? '点击「发布智能体」即可发布当前配置。修改需先在编排中保存，发布成功后生成正式版本。' : '当前配置已发布。可继续编辑并发布新版，也可回退到之前的正式版。'}</p><button type="button" className="as-button" disabled={busy} onClick={onEdit}>返回编辑</button></div>
      </div>
    </section>}
    <section className="as-inspector-card" aria-label="当前正式版"><strong>当前正式版</strong>{pointer ? <>
      <p>v{pointer.publishedVersion ?? currentVersion?.version ?? '—'} · 已发布</p>
      <div className="as-inline-actions">{releases.data?.channels?.mobile && <button type="button" className="as-button" disabled={busy} onClick={() => onExperience(pointer.id)}>查看手机体验</button>}<button type="button" className="as-button" disabled={busy || !pointer.previousReleaseId} onClick={() => setRollback({ id: pointer.previousReleaseId!, version: previousRelease?.version, key: clientUuid() })}>回退上一版本</button></div>
      {!releases.data?.channels?.mobile && !releases.data?.channels?.external && <p>手机体验与对外调用渠道尚未接入。</p>}
      {!pointer.previousReleaseId && <p>当前是首个正式版，暂无可回退版本。</p>}
      {streamUrl && <details className="as-release-api"><summary>对外调用接口</summary><div className="as-field"><label htmlFor="agent-stream-url">外部流式调用地址（POST）</label><input id="agent-stream-url" readOnly value={streamUrl}/><div className="as-inline-actions"><button type="button" className="as-button" onClick={() => void navigator.clipboard.writeText(streamUrl).catch(() => setError('复制失败，请手动复制地址'))}>复制地址</button><a className="as-button" href="#/settings?tab=api-keys">管理 API Key</a></div><pre className="as-code">{`POST ${streamUrl}\nAuthorization: Bearer YOUR_API_KEY\nIdempotency-Key: a-unique-request-id\nContent-Type: application/json\n\n{"input":"你好"}`}</pre></div></details>}
    </> : <p>尚未发布。首次发布成功后生成 v1。</p>}</section>
    {versions.isPending ? <p role="status">正在读取正式版本…</p> : versions.data?.items.length ? <section aria-label="正式版本记录"><div className="as-table-scroll"><table><thead><tr><th>智能体版本</th><th>发布时间</th><th>状态</th><th>操作</th></tr></thead><tbody>{versions.data.items.map(version => <tr key={version.id}><td>v{version.version}</td><td>{new Date(version.createdAt).toLocaleString('zh-CN')}</td><td>{version.id === currentVersion?.id ? '当前使用' : '历史正式版'}</td><td><button type="button" className="as-button" disabled={busy || version.id === currentVersion?.id} onClick={() => setRollback({ id: version.releaseId, version: version.version, key: clientUuid() })}>回退到 v{version.version}</button></td></tr>)}</tbody></table></div></section> : !versions.isError && <p className="as-inline-note">暂无正式版本。编辑和保存不产生版本号，发布成功后按 v1、v2…记录。</p>}
    {(versions.data?.items.length ?? 0) > 1 && <div className="as-inspector-card"><div className="as-field"><label>与最新正式版比较</label><Select aria-label="版本差异基线" value={comparison} onValueChange={setComparison}><option value="">选择历史正式版</option>{versions.data?.items.slice(1).map(version => <option key={version.id} value={version.id}>v{version.version}</option>)}</Select></div>{base && latest && <div className="as-version-diff"><div><strong>历史 v{base.version}</strong><pre className="as-code">{JSON.stringify(base.definition, null, 2)}</pre></div><div><strong>最新 v{latest.version}</strong><pre className="as-code">{JSON.stringify(latest.definition, null, 2)}</pre></div></div>}</div>}
    <Dialog open={!!rollback} onOpenChange={open => { if (!open && !busy) setRollback(undefined); }}><DialogContent><DialogTitle>回退{rollback?.version ? `到 v${rollback.version}` : '上一版本'}？</DialogTitle><DialogDescription>直接切换到之前发布的正式版，不产生新版本号。正在运行的请求、历史记录和未发布的编辑内容保持不变。</DialogDescription>{error && <p role="alert">{error}</p>}<div className="as-inline-actions"><button type="button" className="as-button" disabled={busy} onClick={() => setRollback(undefined)}>取消</button><button type="button" className="as-button as-button--primary" disabled={busy} onClick={() => void confirmRollback()}>{busy ? '处理中…' : '确认回退'}</button></div></DialogContent></Dialog>
  </section>;
}
