import { PanelsTopLeft, ClipboardCheck, Eye, FileCode2, LockKeyhole, MessagesSquare, Sprout, SlidersHorizontal } from 'lucide-react';
import { StudioBrandMark } from '@/layout/AgentSidebar';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { api, formatDate, type Actor } from '@/shared/api/client';
import { Button } from '@/shared/ui';
import { builderError, modes, type ModelOptions } from '@/features/studio/builder/session';
import './builtin-agents.css';

const entries = {
  'agent-builder': {
    icon: StudioBrandMark, label: 'Agent Builder', entry: '首页',
    description: '通过对话创建和完善 Agent 草稿，按会话权限确认修改。',
  },
  'skill-builder': {
    icon: FileCode2, label: 'Skill Builder', entry: 'Skills',
    description: '根据需求和物料编写 SKILL.md，生成配套文件。',
  },
  'a2ui-builder': {
    icon: PanelsTopLeft, label: 'Card Designer', entry: '卡片配置',
    description: '按业务场景、配色和数据布局生成 A2UI 卡片，支持基于当前草稿继续调整。',
  },
  'evaluation-seed': {
    icon: Sprout, label: 'Test Generator', entry: '评测中心',
    description: '结合场景、PRD 和接口文档生成种子问题，再扩写测试用例。',
  },
  evaluation: {
    icon: ClipboardCheck, label: 'Evaluator', entry: '评测中心',
    description: '根据确认后的评测标准为智能体的实际回答打分，说明评分依据。',
  },
};

type Definition = {
  name: string; engine: string; version: string; systemPrompt: string; tools: string[];
};
type Builtin = ModelOptions & Definition & {
  agents?: (Definition & { id: keyof typeof entries })[];
  activity: { sessionId: string; action: string; status: string; createdAt: string }[];
};
const statuses: Record<string, string> = { succeeded:'成功', failed:'失败', processing:'处理中' };
const actions: Record<string, string> = {
  start: '新建会话', message: '发送消息', approve: '确认修改', reject: '拒绝修改',
  edit: '同步草稿', mode: '切换权限', save: '保存 Agent', undo: '撤销修改',
};

function HomeDetails({ activity }: Pick<Builtin, 'activity'>) {
  return <>
    <details className="builtin-section">
      <summary><SlidersHorizontal/>会话权限</summary>
      <p>新会话沿用上次选择，已有会话保持原设置。</p>
      {Object.values(modes).map(mode => <div className="builtin-mode" key={mode.label}>
        <strong>{mode.label}</strong>{mode.help}
      </div>)}
    </details>
    <details className="builtin-section">
      <summary><Eye/>运行记录</summary>
      <p>显示当前用户在此空间最近的 50 条操作。</p>
      {activity.length ? activity.map((item, i) => <div className="builtin-activity" key={i}>
        <time dateTime={item.createdAt}>{formatDate(item.createdAt)}</time>
        <strong>{actions[item.action] ?? item.action}</strong>
        <span>{statuses[item.status] ?? item.status}</span>
        <small>会话 {item.sessionId}</small>
      </div>) : <p>暂无运行记录</p>}
    </details>
  </>;
}

function Catalog({ data }: { data: Builtin }) {
  // Older platforms only return the homepage builder. Never invent other configurations.
  const agents = data.agents ?? [{ ...data, id: 'agent-builder' as const }];
  const selected = data.models.find(m => m.id === data.defaultDeploymentId);
  if (!agents.length) return <p role="status">当前没有内置智能体。</p>;
  return <>
    <dl>
      <div><dt>{data.agents ? '会话隔离策略' : '创建助手隔离策略'}</dt>
        <dd>{data.sandboxMode === 'required'
          ? '平台统一强制隔离整个会话，沙箱不可用时停止生成'
          : data.sandboxMode === 'execution' ? '仅执行时隔离，普通对话由网关运行'
          : data.sandboxMode === 'off' ? '原生服务，未启用受控会话' : '策略未确认'}</dd></div>
      <div><dt>创建助手默认模型</dt>
        <dd>{selected ? selected.name + ' · ' + selected.model : data.models.length ? '创建会话时选择' : '当前空间没有可用模型'}</dd></div>
    </dl>
    {agents.map(agent => {
      const entry = Object.hasOwn(entries, agent.id) ? entries[agent.id] : undefined;
      const Icon = entry?.icon ?? StudioBrandMark;
      return <article key={agent.id} aria-label={agent.name}>
        <header>
          <div><Icon/></div>
          <div>
            <h3>{agent.name} <small>{entry?.label}</small></h3>
            {entry && <p><strong>{entry.entry}</strong> · {entry.description}</p>}
          </div>
          <small>{agent.engine} · v{agent.version}</small>
        </header>
        <details className="builtin-section">
          <summary><MessagesSquare/>系统提示词与资源</summary>
          <h4>系统提示词</h4>
          <pre>{agent.systemPrompt}</pre>
          <h4>可用能力</h4>
          <p>{agent.tools.join('、') || '无外部工具'}</p>
          <h4>当前空间可用的模型</h4>
          {agent.id.startsWith('evaluation') && <p>在评测中心选择本次使用的模型。</p>}
          {data.models.length ? data.models.map(m => <p key={m.id}>{m.name} · {m.model}</p>) : <p>暂无可用模型</p>}
        </details>
        {agent.id === 'agent-builder' && <HomeDetails activity={data.activity}/>}
      </article>;
    })}
  </>;
}

export function BuiltinAgents() {
  const actor = useQueryClient().getQueryData<Actor>(['actor']);
  const info = useQuery({
    queryKey: ['agent-builder', 'builtin', actor?.userId, actor?.workspaceId],
    queryFn: ({signal}) => api<Builtin>('/agent-builder/builtin', {signal}),
    retry: false, staleTime: 0,
  });
  return <section className="builtin-agents" aria-label="内置智能体">
    <header><h2>内置智能体</h2><span><LockKeyhole/>仅查看</span></header>
    <p>由平台统一维护。内置智能体不在 Agent 操场或广场中展示。</p>
    {info.isPending ? <p role="status">正在读取内置智能体…</p> :
      info.isError ? <p role="alert">{builderError(info.error)} <Button onClick={() => void info.refetch()}>重试</Button></p> :
      <Catalog data={info.data}/>}
  </section>;
}
