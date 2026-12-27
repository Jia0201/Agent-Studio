import { PanelsTopLeft, ClipboardCheck, FileCode2, LockKeyhole, MessagesSquare, Sprout } from 'lucide-react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { StudioBrandMark } from '@/layout/AgentSidebar';
import type { Actor } from '@/shared/api/client';
import { ErrorMessage, StudioQueryError } from '@/shared/ui';
import { BuiltinActivity } from './BuiltinActivity';
import { readBuiltins, type BuiltinSkill } from './builtinCatalog';
import { isForbidden } from './settingsApi';
import './builtin-agents.css';

const entries = {
  'agent-builder': {icon: StudioBrandMark, label: 'Agent Builder', entry: '首页'},
  'skill-builder': {icon: FileCode2, label: 'Skill Builder', entry: 'Skills'},
  'a2ui-builder': {icon: PanelsTopLeft, label: 'Card Designer', entry: '卡片配置'},
  'evaluation-seed': {icon: Sprout, label: 'Test Generator', entry: '评测中心'},
  evaluation: {icon: ClipboardCheck, label: 'Evaluator', entry: '评测中心'},
};

function githubSource({sourceUrl, revision}: BuiltinSkill) {
  // Only link to a directory at the exact revision packaged by the platform.
  const source = sourceUrl?.match(/^https:\/\/github\.com\/([\w-]+\/[\w.-]+)\/tree\/([a-f0-9]{40})\/[\w.-]+(?:\/[\w.-]+)*$/);
  if (!source || source[2] !== revision || source[0].split('/').some(part => part === '.' || part === '..')) return;
  return {href: source[0], repository: source[1], revision};
}

function MountedSkills({skills}: {skills: BuiltinSkill[]}) {
  return <section className="builtin-mounted" aria-label="已挂载内置 Skills">
    <h4>已挂载内置 Skills · {skills.length}</h4>
    {skills.map(skill => {
      const source = githubSource(skill);
      return <details className="builtin-section" key={skill.id}>
        <summary><FileCode2/><span>{skill.name} <small>({skill.id})</small></span></summary>
        <p>{skill.description}</p>
        <dl>
          {source ? <>
            <div><dt>来源</dt><dd><a href={source.href} target="_blank" rel="noopener noreferrer">
              GitHub · {source.repository}
            </a></dd></div>
            <div><dt>提交版本</dt><dd><code>{source.revision}</code></dd></div>
          </> : skill.sourceUrl && <div><dt>来源</dt><dd>无法验证来源</dd></div>}
          {skill.license && <div><dt>许可证</dt><dd>{skill.license}</dd></div>}
          <div className="builtin-files"><dt>包含文件 · {skill.files.length}</dt>
            <dd>{skill.files.map(file => <code key={file}>{file}</code>)}</dd>
          </div>
        </dl>
        <h4>SKILL.md 规范</h4>
        {skill.instructions ? <pre>{skill.instructions}</pre> : <p>暂无规范正文</p>}
      </details>;
    })}
  </section>;
}

export function BuiltinAgents({workspaceId}: {workspaceId?: string}) {
  const actor = useQueryClient().getQueryData<Actor>(['actor']);
  const scope = ['agent-builder', 'builtin', actor?.userId, workspaceId ?? actor?.workspaceId];
  const info = useQuery({
    queryKey: scope, queryFn: ({signal}) => readBuiltins(signal),
    retry: false, staleTime: 0, gcTime: 0,
  });
  const data = info.isSuccess ? info.data : undefined;
  return <section className="builtin-agents" aria-label="内置智能体">
    <header><h2>内置智能体</h2>
      {data && <small>共 {data.agents.length} 个</small>}
      <span><LockKeyhole/>仅查看</span>
    </header>
    {info.isPending ? <p role="status">正在读取内置智能体…</p> :
      isForbidden(info.error) ? <ErrorMessage message="访问被拒绝，只有平台管理员可以查看内置智能体。"/> :
      !data ? <StudioQueryError error="无法读取内置智能体。" retry={() => info.refetch()} busy={info.isFetching}/> :
      !data.agents.length ? <p role="status">当前没有内置智能体。</p> :
      data.agents.map(agent => {
        const entry = Object.hasOwn(entries, agent.id) ? entries[agent.id as keyof typeof entries] : undefined;
        const Icon = entry?.icon ?? StudioBrandMark;
        return <article key={agent.id} aria-label={agent.name}>
          <header>
            <div><Icon/></div>
            <h3>{agent.name} {entry && <small>{entry.label}</small>}</h3>
            {entry && <small>{entry.entry}</small>}
          </header>
          {agent.skillStatus === 'unavailable' ?
            <p className="builtin-missing" role="status">Skill 挂载不可用，暂时无法查看此助手的配置。</p> : <>
            {!!agent.skills?.length && <MountedSkills skills={agent.skills}/>}
            {!agent.skills && ['agent-builder', 'skill-builder', 'a2ui-builder'].includes(agent.id) &&
              <p className="builtin-missing" role="status">当前服务未返回 Skill 挂载信息。</p>}
            <details className="builtin-section">
              <summary><MessagesSquare/>系统提示词与工具</summary>
              <h4>系统提示词</h4>
              <pre>{agent.systemPrompt}</pre>
              <h4>可用工具</h4>
              <p>{agent.tools.join('、') || '无外部工具'}</p>
            </details>
          </>}
          {agent.id === 'agent-builder' && <BuiltinActivity items={data.activity} scope={scope}/>}
        </article>;
      })}
  </section>;
}
