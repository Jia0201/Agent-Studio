import { BindingNames } from '@/features/knowledge/KnowledgeBinding';
import { useCallback, useLayoutEffect, useRef, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { workbenchScope } from '@/shared/api/workbenchServices';
import { AlertCircle, ArrowLeft, CircleCheck, CircleDashed, MessageSquareText, Plus, Undo2, X } from 'lucide-react';
import { api, type Deployment } from '@/shared/api/client';
import { SessionDownloads } from '@/shared/ui/SessionFiles';
import { Button, RefreshButton } from '@/shared/ui';
import { StudioBrandMark } from '@/layout/AgentSidebar';
import type { RuntimeResource, useAgentResources } from '@/features/agents/components/ResourceBinding';
import { Composer } from './Composer';
import { fitsRuntime, runtimeNames } from './BuilderRuntimeField';
import { BuilderEditor } from './BuilderEditor';
import { BuilderRecords, draftPhase, DraftStatus } from './BuilderRecords';
import { BuilderReply } from '@/shared/ui/BuilderReply';
import { builderError, builderExecutionError, draftChanged, resourceFields, resourceId, type Draft, type Session } from './session';
import type { Builder } from './useBuilder';

export function BuilderNotice({ builder: b, scope = 'home' }: {
  builder: Builder; scope?: 'home' | 'chat' | 'editor';
}) {
  const showShared = scope !== 'editor';
  const showError = !!b.error && (
    scope === 'home'
      ? true
      : scope === 'editor'
        ? b.errorSource === 'editor' && !b.unknown && !b.conflict
        : b.errorSource !== 'editor' || !!b.unknown || !!b.conflict
  );
  const showIndexError = showShared && b.index.isError;
  const showReading = showShared && b.busy?.action === 'read';
  const showConflict = showShared && !!b.conflict;
  if (!showIndexError && !showReading && !showError && !showConflict) return null;
  return <div className={`ab-notice-slot ab-notice-slot--${scope}`}>
    {showIndexError && <div className="ab-query-error">
      <AlertCircle aria-hidden="true"/>
      <span role="alert">{builderError(b.index.error)}</span>
      <RefreshButton label="重新加载" busy={b.index.isFetching} onRefresh={() => b.index.refetch()} />
    </div>}
    {showReading && <div className="ab-hint" role="status">正在读取会话…</div>}
    {showError && <div className="ab-error" role="alert">
      <AlertCircle aria-hidden="true"/>
      <span className="ab-error__text">
        {b.error}{b.unknown && ' 请先核对最新会话，避免重复提交。'}
      </span>
      <span className="ab-error__actions">
        {b.stopChecking && <Button size="sm" variant="ghost" onClick={b.stopChecking}>停止核对</Button>}
        {b.refresh && <Button size="sm" disabled={!!b.busy && !b.retryWrite} onClick={b.refresh}>
          {b.retryWrite ? '重试保存队列' : b.unknown ? '核对结果' : '重新读取'}
        </Button>}
        {!b.unknown && !b.conflict && !b.refresh && (
          <button type="button" className="ab-error__close" aria-label="关闭错误提示" onClick={b.dismissError}>
            <X aria-hidden="true"/>
          </button>
        )}
      </span>
    </div>}
    {showConflict && b.conflict && <div className="ab-error" role="alert">
      <AlertCircle aria-hidden="true"/>
      <span className="ab-error__text">
        会话已有更新。{b.conflict.pending ? '最新会话有待确认的操作，请先复制需要保留的手动修改。' :
          '可保留手动修改的字段，其余字段将读取最新内容。'}
      </span>
      <span className="ab-error__actions">
        {!b.conflict.pending && <Button size="sm" onClick={() => b.resolveConflict(true)}>保留手动修改</Button>}
        <Button size="sm" onClick={() => b.resolveConflict(false)}>放弃手动修改并刷新</Button>
      </span>
    </div>}
  </div>;
}

export function BuilderQueue({builder:b}: {builder:Builder}) {
  if (!b.outbox.length) return null;
  return <div className="ab-outbox">
    <div role="status">
      {b.paused ? '已暂停' : '排队中'} · {b.outbox.length}
      {b.paused && b.session && !b.locked && !b.session.pending &&
        <button type="button" disabled={b.writing} onClick={b.resume}>{b.retryHead ? '重试发送' : '继续发送'}</button>}
    </div>
    <ol aria-label="待发送消息">
      {b.outbox.map(({id, command, attachmentNames = command.attachments?.map(f=>f.name)}, i) => <li key={id}>
        <span title={command.input}>{command.input}</span>
        {!!attachmentNames?.length && <small title={attachmentNames.join('、')}>{attachmentNames.length} 个附件</small>}
        <button type="button" disabled={b.writing} aria-label={'移除排队消息 '+(i+1)} onClick={()=>b.removeMessage(id)}><X/></button>
      </li>)}
    </ol>
  </div>;
}

function ProposedFields({ change, resources, models, showSummary, routed }: {
  change: Partial<Draft>; resources?: RuntimeResource[]; models: Deployment[]; showSummary: boolean; routed: boolean;
}) {
  const execution = change.execution;
  const labels = { skill: 'Skills', mcp: 'MCP' };
  return <>
    {showSummary && change.runtime && <p>执行底座 → {runtimeNames[change.runtime]}</p>}
    {showSummary && change.knowledgeBindings && <p>修改后的知识库 · {change.knowledgeBindings.length
      ? <BindingNames pins={change.knowledgeBindings}/> : '无'}</p>}
    {showSummary && change.a2uiEnabled !== undefined && <p>A2UI 动态交互卡片 · {change.a2uiEnabled ? '开启' : '关闭'}</p>}
    {showSummary && change.a2uiCardIds && <p>挂载已发布卡片 · {change.a2uiCardIds.length ? `${change.a2uiCardIds.length} 张` : '无'}</p>}
    {showSummary && Object.entries(resourceFields).map(([kind, field]) => {
      const ids = change[field];
      if (!ids) return null;
      const names = ids.map(id => resources?.find(r => kind === r.type && resourceId(r) === id)?.name ??
        (resources ? '暂时无法读取资源名称' : '正在读取资源…'));
      return <p key={field}>修改后的 {labels[kind as keyof typeof labels]} · {names.join('、') || '无'}</p>;
    })}
    {execution && <details>
      <summary>查看待应用的执行设置</summary>
      <p>{execution.mode === 'plan' ? '计划执行' : '自主执行'} · {{single:'单智能体', supervisor:'主从协作', teams:'AI Teams'}[execution.collaboration]}</p>
      <p>最大轮次 {execution.maxIterations || '默认'} · 超时 {execution.timeoutSeconds || '默认'} · Token 上限 {execution.maxTokens === '' ? '默认' : execution.maxTokens}</p>
      {routed && execution.mode === 'plan' && <p>最多 {Math.min(16,execution.steps || 16)} 步</p>}
      {!routed && execution.mode === 'plan' && <p>最多 {execution.steps || 20} 步 · {execution.replan
        ? '重新规划 ' + (execution.replans === '' ? 3 : execution.replans) + ' 次' : '不调整计划'} · {execution.showProgress ? '展示进度' : '隐藏进度'}</p>}
      {execution.collaboration === 'supervisor' && <p>主智能体负责分派与汇总 · {execution.members.length} 个子智能体</p>}
      {execution.collaboration === 'teams' && <p>负责人 · {execution.members.find(m => m.id === execution.leader)?.name || '主智能体'}</p>}
      {execution.collaboration !== 'single' && execution.members.map(member =>
        <p key={member.id}>{member.name} · {member.role || '未指定职责'} · {member.deploymentId ? models.find(model => model.id === member.deploymentId)?.name ?? '原模型暂不可用' : routed ? '使用默认模型' : '沿用入口执行模型'}</p>)}
      {!routed && execution.collaboration === 'teams' && <>
        <p>负责人可委派给团队中的其他成员。最多并行 {execution.parallelism || 4} 项任务。</p>
        <p>{execution.shareProgress ? '共享进度' : '不共享进度'} · {execution.discussion ? '最多讨论 ' + (execution.rounds || 3) + ' 轮' : '禁止讨论'} · {execution.review ? '允许互审' : '禁止互审'} · {execution.reassign ? '允许重新分配' : '禁止重新分配'}</p>
      </>}
    </details>}
    {change.systemPrompt !== undefined && <details>
      <summary>查看待应用的主智能体描述</summary>
      <pre>{change.systemPrompt || '清空主智能体描述'}</pre>
    </details>}
  </>;
}

export function BuilderWorkspace({ session: s, builder: b, models, home, onHref, query, previewOnly = false }: {
  session: Session; builder: Builder; previewOnly?: boolean;
  models: Deployment[]; home: (fresh: boolean) => void; onHref: (href: string) => void;
  query: ReturnType<typeof useAgentResources>;
}) {
  const client = useQueryClient();
  const deployments = useQuery({
    queryKey: ['deployments', ...workbenchScope(client)],
    queryFn: ({ signal }) => api<Deployment[]>('/deployments', { signal }),
    // Full deployment details belong to the editable form. Starting a turn only needs the selected ID.
    enabled: !b.busy?.starting,
    staleTime: 30_000,
  });
  const choices = deployments.data ?? models;
  const directory = b.index.data?.models;
  const isolation = b.index.data?.sandboxMode;
  const incompatible = !fitsRuntime(s.draft.runtime, choices.find(item => item.id === s.draft.deploymentId), directory,isolation);
  const [pane, setPane] = useState<'chat'|'config'>('chat');
  const log = useRef<HTMLDivElement>(null);
  const following = useRef(true);
  const followReply = useCallback(() => {
    if (log.current && following.current) log.current.scrollTop = log.current.scrollHeight;
  }, []);
  const dirty = draftChanged(s);
  const requiresModel = !s.draft.deploymentId && isolation !== 'execution';
  const validation = builderExecutionError(s.draft, isolation, directory, b.index.data?.defaultDeploymentId) || (s.draft.knowledgeBindings?.length && s.draft.execution?.leader
    ? '请取消知识库挂载，或恢复主智能体为团队负责人。' : '');
  const runtimeError = incompatible ? '请在 Agent 配置中重新选择兼容模型。' : '';
  const tooLong = (s.pending?.systemPrompt ?? s.draft.systemPrompt).length > 32000;
  const locked = b.locked || !!s.pending;
  const saving = b.busy?.action === 'save';
  const syncing = b.busy?.action === 'edit';
  const caption = previewOnly ? '执行策略仅供预览，无法保存到 Agent。' :
    runtimeError || (validation ? '请在 Agent 配置中修改。' + validation :
    requiresModel && !s.pending && !b.busy ? '保存前请在 Agent 配置中选择目标模型。' : '');
  const assistant = b.index.data?.models.find(m => m.id === s.builderDeploymentId);
  const phase = draftPhase(b.busy?.draftProgress, b.busy?.records);
  useLayoutEffect(() => {
    if (b.busy?.input) following.current = true;
  }, [b.busy?.input]);
  useLayoutEffect(followReply, [followReply, s.turns, pane, b.busy?.input, b.busy?.records, phase?.label]);
  // Append-only within this session. The preview and its receipt share one keyed row.
  const turns = b.busy?.input ? [...s.turns, undefined] : s.turns;
  return <div className="ab-workspace" data-pane={pane}>
    <header className="ab-toolbar">
      <Button variant="ghost" aria-label="返回首页" onClick={() => home(false)} disabled={!b.canLeave}><ArrowLeft/><span>返回首页</span></Button>
      <strong>{s.draft.name || '新建 Agent'}</strong>
      <span className="ab-state" role="status" data-dirty={dirty}>{s.pending ? '待确认' : previewOnly ? '执行策略仅预览' :
        syncing ? '正在同步…' : b.busy?.input ? phase?.title ?? '处理中' :
        b.modified ? b.syncPaused ? '同步已暂停' : '等待同步' : dirty ? '会话已同步' : '草稿已保存'}</span>
      <div className="studio-toolbar-spacer"/>
      <Button variant="ghost" aria-label="新建会话" disabled={!b.canLeave} onClick={() => home(true)}><Plus/><span>新建</span></Button>
      {b.modified && b.syncPaused && !b.unknown && !b.conflict && <Button disabled={locked || tooLong || !!validation}
        onClick={b.sync} title="将手动修改同步到当前创建会话">重新同步</Button>}
      {!previewOnly && <Button variant="default" disabled={locked || b.writing || !!b.outbox.length || requiresModel || !s.draft.name.trim() || tooLong || !dirty || !!validation || !!runtimeError}
        loading={saving} loadingLabel="正在保存…" onClick={b.save}>保存 Agent</Button>}
      {s.application && <Button disabled={locked || syncing || dirty} onClick={() => onHref('/agents/members?application=' + s.application!.application.id)}>打开操场</Button>}
    </header>
    <div className="ab-switch">
      <button aria-pressed={pane === 'chat'} onClick={() => setPane('chat')}>需求沟通</button>
      <button aria-pressed={pane === 'config'} onClick={() => setPane('config')}>Agent 配置</button>
    </div>
    <div className="ab-split">
      <section className="ab-panel ab-chat" aria-label="需求沟通">
        <header><MessageSquareText/>需求沟通<small title={assistant?.model}>创建助手 · {assistant?.name ?? '当前会话模型'}</small></header>
        <div className="ab-log" role="log" ref={log} onScroll={({currentTarget: el}) => {
          following.current = el.scrollHeight - el.clientHeight - el.scrollTop < 40;
        }}>
          {turns.map((t, index) => {
            if (!t) return <div key={index}>
              <p className="ab-user">{b.busy?.input}</p>
              <div className="ab-assistant"><StudioBrandMark/>创建助手</div>
              <BuilderRecords records={b.busy?.records} replying={!!b.busy?.reply} recovering={!!b.running} drafting={!!phase}/>
              <BuilderReply key="reply" text={b.busy?.reply} streaming={!phase} onReveal={followReply}/>
              {phase && <DraftStatus label={phase.label}/>}
            </div>;
            const last = index === s.turns.length - 1;
            const waiting = last && !!s.pending && t.state === 'pending';
            const rejected = t.state === 'rejected';
            const kept = rejected && t.summary.some(item => item.startsWith('已更新'));
            return <div key={index}>
              <p className="ab-user">{t.input}</p>
              <SessionDownloads sessionId={s.id} runId={t.runId} files={t.attachments}/>
              <div className="ab-assistant"><StudioBrandMark/>创建助手</div>
              <BuilderRecords records={t.records} turn={t}/>
              <BuilderReply key="reply" text={t.reply} streaming={false} onReveal={followReply}/>
              <SessionDownloads sessionId={s.id} runId={t.runId} files={t.generatedFiles} generated/>
              {waiting && <p>请确认以下变更，再应用到草稿。</p>}
              {rejected && <p>已拒绝待确认的变更。{kept && '本轮已自动更新的字段仍然保留。'}</p>}
              {t.state === 'undone' && <p>已撤销本次修改。</p>}
              {t.state === 'applied' && !t.reply && <p>已更新草稿。</p>}
              {(waiting || kept || (t.state === 'applied' && t.summary.length > 0)) && <div className="ab-summary" data-pending={waiting}>
                {t.summary.map((item, i) => {
                  const applied = t.state === 'applied' || item.startsWith('已更新');
                  const label = item.replace(/^(已更新|待确认) · 更新系统提示词$/, '$1 · 主智能体描述');
                  return <div key={i}>{applied ? <CircleCheck/> : <CircleDashed/>}
                    {rejected ? label.replace(/^待确认/, '已拒绝') : label}
                  </div>;
                })}
                {waiting && <ProposedFields routed={isolation === 'execution'} change={s.pending!} resources={query.data} models={choices} showSummary={!t.summary.some(item => item.startsWith('待确认'))}/>}
                {waiting && <footer>
                  <Button size="sm" disabled={b.locked} onClick={() => b.act('reject')}>拒绝</Button>
                  <Button size="sm" variant="default" disabled={tooLong || b.locked} onClick={() => b.act('approve')}>确认修改</Button>
                </footer>}
              </div>}
              {last && s.undo && !s.pending && !syncing && !b.modified && <button className="ab-undo" disabled={b.locked}
                onClick={() => b.act('undo')}><Undo2/>撤销本次修改</button>}
            </div>;
          })}
        </div>
        {tooLong && <p className="ab-error" role="alert">主智能体描述超过 32000 字，请精简后再保存。</p>}
        <BuilderNotice builder={b} scope="chat"/>
        <BuilderQueue builder={b}/>
        <Composer saving={saving} generating={!!b.busy?.input || !!b.outbox.length || !!s.pending} value={b.input} onValue={b.setInput} mode={s.mode} onMode={b.onMode}
          onSend={b.message} files={b.files} disabled={b.writing || (b.locked && !b.busy?.input)} blocked={tooLong || !!(b.modified && validation)}/>
        {caption && <div className="ab-caption">{caption}</div>}
      </section>
      <BuilderEditor draft={s.draft} savedDefinition={s.application?.draft?.definition} pending={!!s.pending}
        runtimeError={runtimeError} isolation={isolation} deployments={deployments} models={choices} directory={directory} defaultId={b.index.data?.defaultDeploymentId} query={query} locked={locked}
        notice={<BuilderNotice builder={b} scope="editor"/>}
        onEdit={b.setEdited} onKnowledge={() => onHref('/knowledge')}/>
    </div>
  </div>;
}
