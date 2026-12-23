import { BookOpenText, Bot, Brain, Eye, FileCode2, Plug, UserRound, X } from 'lucide-react';
import type { Deployment } from '@/shared/api/client';
import { Button, Dialog, DialogClose, DialogContent, DialogDescription, DialogTitle, DialogTrigger } from '@/shared/ui';
import type { useAgentResources } from '@/features/agents/components/ResourceBinding';
import { roleChoices, roleSummary } from '@/features/agents/creation/modelRoles';
import { initialExecution, type ExecutionDraft } from '@/features/agents/creation/execution';
import { contextSummary } from '@/features/agents/creation/nativeContext';
import { runtimeNames } from './BuilderRuntimeField';
import { resourceFields, resourceId, type Draft } from './session';
import { BindingNames as KnowledgeNames } from '@/features/knowledge/KnowledgeBinding';
import './preview.css';

const collaboration = { single:'单智能体', supervisor:'主从协作', teams:'AI Teams' };
const bindings = [
  { kind:'skill', name:'Skills', Icon:FileCode2 },
  { kind:'mcp', name:'MCP', Icon:Plug },
  { kind:'memory', name:'记忆', Icon:Brain },
] as const;

type Props = {
  draft: Draft;
  models: Deployment[];
  modelsPending: boolean;
  query: ReturnType<typeof useAgentResources>;
  pending: boolean;
  delegationNotice: string;
};

export function BuilderPreview(props: Props) {
  return <Dialog>
    <DialogTrigger asChild>
      <button type="button" className="ab-preview-trigger" title="预览配置"><Eye aria-hidden="true"/>预览</button>
    </DialogTrigger>
    <DialogContent className="ab-preview">
      <PreviewContent {...props}/>
    </DialogContent>
  </Dialog>;
}

function PreviewContent({ draft, pending, delegationNotice, models, modelsPending, query }: Props) {
  const execution = draft.execution ?? initialExecution();
  const { mode, collaboration: kind } = execution;
  const children = kind === 'single' ? [] : execution.members;
  const roles = execution.modelRoles && roleSummary(execution.modelRoles, roleChoices(models));
  const modelLabel = (id: string | null) => !id ? '使用默认模型' :
    models.find(model => model.id === id)?.config.model || (modelsPending ? '正在读取模型…' : '模型暂不可用');
  const mainName = draft.name.trim() || '未命名智能体';
  const main = { key:'main', main:true, name:mainName, resources:draft, role:'', model:modelLabel(draft.deploymentId), leader:false };
  const members = children.map((member, i) => ({
    key:'member_' + member.id, main:false, resources:member, name:member.name.trim() || '未命名成员 ' + (i + 1), role:member.role,
    model:modelLabel(member.deploymentId || (roles ? null : draft.deploymentId)),
    leader:kind === 'teams' && member.id === execution.leader,
  }));
  const lead = members.find(member => member.leader) ?? main;
  const others = [main, ...members].filter(member => member !== lead);
  const role = (member: typeof main | typeof members[number]) => member === lead
    ? kind === 'teams' ? '团队负责人' : '主智能体'
    : member.main ? '主智能体' : kind === 'teams' ? '团队成员' : '子智能体';

  return <>
    <header>
      <div>
        <DialogTitle>配置预览</DialogTitle>
        <DialogDescription>共 {members.length + 1} 个智能体 · {collaboration[kind]} · {mode === 'plan' ? '计划执行' : '自主执行'} · {draft.runtime ? runtimeNames[draft.runtime] : '沿用原底座'}</DialogDescription>
      </div>
      <DialogClose asChild><Button variant="ghost" size="icon" aria-label="关闭预览"><X/></Button></DialogClose>
    </header>
    <div className="ab-preview-body">
      {pending && <p className="ab-preview-note">预览仅包含当前草稿，待确认的修改尚未应用。</p>}
      {roles && <dl className="ab-role-summary">
        <div><dt>决策模型</dt><dd>{roles.decision}</dd></div>
        <div><dt>编排模型</dt><dd>{roles.orchestration}</dd></div>
      </dl>}
      <section aria-label="智能体分工">
        <ol className="ab-roster">
          {[lead, ...others].map(member => <li key={member.key}>
            <div className="ab-roster-icon">{member === lead ? <Bot/> : <UserRound/>}</div>
            <div>
              <div className="ab-roster-title"><strong>{member.name}</strong><span>{role(member)}</span></div>
              {member.role && <p>{member.role}</p>}
              {member === lead && !!others.length && <p>负责分派任务并汇总结果</p>}
            </div>
            <small>执行模型 · {member.model}</small>
            <dl className="ab-bindings" aria-label={member.name+' 的挂载资源'}>
              {bindings.map(({kind, name, Icon}) => (kind !== 'memory' || (member.main && draft.memoryResourceIds.length > 0)) && <div key={kind}>
                <dt><Icon/>{name}</dt>
                <dd><BindingNames kind={kind} ids={boundIds(member.resources, kind)} query={query}/></dd>
              </div>)}
            </dl>
          </li>)}
        </ol>
        {delegationNotice && <p className="ab-preview-note">{delegationNotice}</p>}
        {kind !== 'single' && !children.length && <p className="ab-preview-note">
          {kind === 'supervisor' ? '尚未添加子智能体' : '尚未添加团队成员'}
        </p>}
      </section>
      <p className="ab-preview-knowledge"><BookOpenText/>知识库<span>
        {draft.knowledgeBindings?.length ? <KnowledgeNames pins={draft.knowledgeBindings}/> : '未挂载'}
      </span></p>
      {!!others.length && !!draft.memoryResourceIds.length &&
        <p className="ab-preview-note">草稿中已选记忆，当前多智能体运行暂不支持使用记忆。</p>}
      <details className="ab-preview-more">
        <summary>主智能体描述与执行设置</summary>
        <p>{draft.systemPrompt || '尚未填写主智能体描述'}</p>
        <ExecutionInfo value={execution}/>
      </details>
    </div>
    <footer><DialogClose asChild><Button>继续编辑</Button></DialogClose></footer>
  </>;
}

type MemberBindings = Partial<Pick<Draft, 'skillVersionIds' | 'mcpConnectionIds' | 'memoryResourceIds'>>;

function boundIds(resources: MemberBindings, kind: keyof typeof resourceFields) {
  return resources[resourceFields[kind]] ?? [];
}

function BindingNames({ kind, ids, query }: {
  kind: keyof typeof resourceFields; ids: string[]; query: Props['query'];
}) {
  if (!ids.length) return <>未挂载</>;
  if (query.isPending) return <>正在读取资源…</>;
  if (query.isError) return <span>资源名称读取失败 <button onClick={() => void query.refetch()}>重试</button></span>;
  return <>{ids.map(id => {
    const match = query.data.find(item => item.type === kind && resourceId(item) === id);
    return <span key={id} className="ab-binding-name">{match?.name || '资源暂不可用'}</span>;
  })}</>;
}

function ExecutionInfo({ value: v }: { value: ExecutionDraft }) {
  const rules = [v.shareProgress && '共享进度', v.discussion && '讨论至多 ' + (v.rounds || 3) + ' 轮',
    v.review && '交叉审核', v.reassign && '重新分配任务'].filter(Boolean);
  return <>
    <p>最大轮次 {v.maxIterations || '默认'} · 超时 {v.timeoutSeconds === '' ? '默认' : v.timeoutSeconds + ' 秒'} · Token 上限 {v.maxTokens === '' ? '默认' : v.maxTokens}</p>
    {contextSummary(v) && <p>上下文压缩 · {contextSummary(v)}</p>}
    {v.modelRoles && v.mode === 'plan' && <p>最多 {Math.min(16,v.steps || 16)} 步</p>}
    {!v.modelRoles && v.mode === 'plan' && <p>最多 {v.steps || 20} 步 · {v.replan ? '最多重新规划 ' + (v.replans === '' ? 3 : v.replans) + ' 次' : '不调整计划'} · {v.showProgress ? '展示进度' : '隐藏进度'}</p>}
    {!v.modelRoles && v.collaboration === 'teams' && <p>{['最多并行 ' + (v.parallelism || 4) + ' 项任务', ...rules].join(' · ')}</p>}
  </>;
}
