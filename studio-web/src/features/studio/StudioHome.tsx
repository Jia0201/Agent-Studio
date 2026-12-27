import { useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { workbenchScope } from '@/shared/api/workbenchServices';
import { ChartNoAxesCombined, Headphones, Layers, Network, NotebookPen } from 'lucide-react';
import { Button, RefreshButton, Select } from '@/shared/ui';
import { api, formatDate, type Deployment } from '@/shared/api/client';
import { chatModelLabel } from '@/shared/api/modelDefault';
import { useNavigationGuard } from './useNavigationGuard';
import { HomeOverview } from './HomeOverview';
import { NameText } from '@/shared/ui/NameText';
import type { StudioPageId } from '@/router';
import { runHref, runStatusLabels, type StudioActivity, type StudioRun } from './contracts';
import { useAgentResources } from '@/features/agents/components/ResourceBinding';
import { Composer } from './builder/Composer';
import { BuilderHistory } from './builder/BuilderHistory';
import { CreationOrbit } from './builder/CreationOrbit';
import { CreationBear } from './builder/CreationBear';
import { BuilderWorkspace, BuilderNotice } from './builder/BuilderWorkspace';
import type { Session } from './builder/session';
import { useBuilder } from './builder/useBuilder';
import './builder/builder.css';

export function StudioRunsTable({runs,onHref}:{runs:StudioRun[];onHref:(href:string)=>void}) {
  return <div className="studio-table-scroll"><table className="studio-table"><thead><tr><th>执行任务</th><th>Agent</th><th>状态</th><th>耗时</th><th>执行时间</th><th>操作</th></tr></thead><tbody>{runs.map(run=><tr key={run.id}><td><button type="button" className="studio-run-title" onClick={()=>onHref(runHref(run))}><Network/>{run.input||'未提供任务名称'}</button></td><td><NameText name={run.applicationName}/></td><td><span className={`studio-status studio-status--${run.status}`}>{runStatusLabels[run.status]??run.status}</span></td><td>{run.durationMs!=null?`${run.durationMs} ms`:run.completedAt?`${Math.max(0,new Date(run.completedAt).getTime()-new Date(run.createdAt).getTime())} ms`:'未采集'}</td><td><time dateTime={run.createdAt}>{formatDate(run.createdAt)}</time></td><td><Button variant="ghost" onClick={()=>onHref(runHref(run))}>链路</Button></td></tr>)}</tbody></table></div>;
}

export function StudioHome({ onNavigate, onHref, deployments, active, initialSession, previewOnly }: {
  onNavigate: (page: StudioPageId) => void;
  onHref: (href: string) => void;
  deployments: Deployment[];
  active: boolean;
  initialSession?: Session;
  previewOnly?: boolean;
}) {
  const client = useQueryClient();
  const overview = useQuery({
    queryKey: ['studio-overview', 'activity', ...workbenchScope(client)],
    queryFn: ({ signal }) => api<StudioActivity>('/studio/overview?section=activity', { signal }),
    enabled: active,
  });
  const [focus, setFocus] = useState(0);
  const builder = useBuilder(active, initialSession);
  const { session, locked, index, modelId, loadingDefault, setInput } = builder;
  const modelBlocked = loadingDefault || !modelId || index.isError;
  const hasFiles = builder.files.reading || builder.files.files.length > 0;
  const keepComposer = builder.guard || hasFiles || !!builder.input || !!builder.busy || builder.writing ||
    !!builder.error || !!builder.outbox.length;
  const models = index.data?.models ?? [];
  const resources = useAgentResources();
  const guard = useNavigationGuard(active && builder.guard, {
    title: '离开创建页面？', description: '未发送的内容和未同步的手动修改会丢失。离开不会取消已提交的请求，可在会话中查看最新结果。',
  });
  return <section className={'studio-home' + (session ? ' studio-home--building' : '')} aria-label="工作台首页">
    <BuilderHistory active={active} builder={builder}>
    {session ? <BuilderWorkspace key={session.id} session={session} builder={builder} previewOnly={previewOnly}
      models={deployments} query={resources} onHref={onHref}
      home={fresh => { void builder.openSession(''); if (fresh) setFocus(n => n+1); }}/>
    : <div className="studio-home-dashboard">
      <HomeOverview active={active} overview={overview} index={index} onNavigate={onNavigate} onHref={onHref}>
      {unavailable => <section className="studio-home-hero ab-hero" aria-label="从需求创建 Agent"
        hidden={unavailable && !keepComposer}>
        <h1>创建 Agent 应用</h1>
        <p>描述你的业务需求，在对话中完善 Agent 配置。</p>
        <div className="creation-stage">
          {active && !unavailable && <div className="creation-scene"><CreationOrbit home /><CreationBear home /></div>}
          {(!unavailable || builder.error || builder.busy) && <BuilderNotice builder={builder} scope="home"/>}
          <Composer initial value={builder.input} onValue={setInput} focusToken={focus} onSend={builder.start} files={builder.files}
            mode={builder.preference} onMode={builder.onMode} disabled={locked || builder.writing} blocked={modelBlocked}>
            {models.length > 0 &&
              <Select aria-label="创建助手模型" value={modelId} onValueChange={builder.selectModel}
                disabled={locked || builder.writing || loadingDefault || index.isError}>
                {!modelId && <option value="" disabled>选择创建助手模型</option>}
                {models.map(model => <option key={model.id} value={model.id}>{chatModelLabel(model.name, model.model)}</option>)}
              </Select>}
          </Composer>
        </div>
        {index.isSuccess && !loadingDefault && !modelId && <div role="status" className="ab-hint">
          {models.length ? '请选择创建助手模型，或在「模型管理」中设置默认模型。' :
            '当前空间没有可用的对话模型，请在「模型管理」中添加模型并设为默认。'}
          <RefreshButton label="刷新模型" onRefresh={() => index.refetch()}/>
        </div>}
        <div className="studio-home-suggestions">
          {([['创建一个客服 Agent', Headphones], ['生成营销内容工作流', NotebookPen], ['分析我的业务数据', ChartNoAxesCombined]] as const).map(([text, Icon]) =>
            <button type="button" key={text} disabled={locked || builder.writing}
              onClick={() => { setInput(text); setFocus(n => n + 1); }}><Icon/>{text}</button>)}
          <button type="button" onClick={() => onNavigate('P26')}><Layers/>从模板创建应用</button>
        </div>
      </section>}
      </HomeOverview>
    </div>}
    </BuilderHistory>
    {guard}
  </section>;
}
