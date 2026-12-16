import { Eye, LockKeyhole, MessagesSquare, SlidersHorizontal } from 'lucide-react';
import { StudioBrandMark } from '@/layout/AgentSidebar';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { api, formatDate, type Actor } from '@/shared/api/client';
import { Button } from '@/shared/ui';
import { builderError, modes, type ModelOptions } from '@/features/studio/builder/session';
import './builtin-agents.css';

type Builtin = ModelOptions & {
  name: string; engine: string; version: string; systemPrompt: string; tools: string[];
  activity: { sessionId: string; action: string; status: string; createdAt: string }[];
};
const statuses: Record<string, string> = { succeeded:'成功', failed:'失败', processing:'处理中' };
const actions: Record<string, string> = {
  start: '新建会话', message: '发送消息', approve: '确认修改', reject: '拒绝修改',
  edit: '同步草稿', mode: '切换权限', save: '保存 Agent', undo: '撤销修改',
};

export function BuiltinAgents() {
  const actor = useQueryClient().getQueryData<Actor>(['actor']);
  const info = useQuery({
    queryKey: ['agent-builder', 'builtin', actor?.userId, actor?.workspaceId],
    queryFn: ({signal}) => api<Builtin>('/agent-builder/builtin', {signal}),
    retry: false, staleTime: 0,
  });
  const data = info.data;
  const selected = data?.models.find(m => m.id === data.defaultDeploymentId);

  return <section className="builtin-agents" aria-label="内置智能体">
    <header><h2>内置智能体</h2><span><LockKeyhole/>仅查看</span></header>
    <p>由平台统一维护。内置智能体不在 Agent 操场或广场中展示。</p>
    {info.isPending ? <p role="status">正在读取创建助手配置…</p> :
      info.isError ? <p role="alert">{builderError(info.error)} <Button onClick={() => void info.refetch()}>重试</Button></p> :
      data && <article>
      <header>
        <div><StudioBrandMark/></div>
        <div><h3>{data.name} <small>Agent Builder</small></h3>
          <p>通过对话整理业务需求，协助用户创建和完善 Agent 草稿。</p>
        </div>
      </header>
      <dl>
        <div><dt>使用入口</dt><dd>首页 / 创建 Agent 应用</dd></div>
        <div><dt>执行底座</dt><dd>{data.engine}</dd></div>
        <div><dt>创建助手隔离策略</dt><dd>{data.sandboxMode === 'required'
          ? '平台统一强制隔离整个会话，沙箱不可用时停止生成'
          : data.sandboxMode === 'execution' ? '仅执行时隔离，普通对话由网关运行'
          : data.sandboxMode === 'off' ? '原生服务，未启用受控会话' : '策略未确认'}</dd></div>
        <div><dt>默认模型</dt><dd>{selected ? selected.name + ' · ' + selected.model : data.models.length ? '由用户创建会话时选择' : '当前空间没有可用模型'}</dd></div>
        <div><dt>发布版本</dt><dd>{data.version}</dd></div>
      </dl>
      <div className="builtin-section">
        <h3><SlidersHorizontal/>会话权限</h3>
        <p>用户在创建页面选择权限。新会话沿用上次选择，已有会话保持原设置。</p>
        {Object.values(modes).map(mode => <div className="builtin-mode" key={mode.label}><strong>{mode.label}</strong>{mode.help}</div>)}
      </div>
      <details className="builtin-section">
        <summary><MessagesSquare/>系统提示词与资源</summary>
        <h4>系统提示词</h4>
        <pre>{data.systemPrompt}</pre>
        <h4>可用工具</h4>
        <p>{data.tools.join('、') || '暂无可用工具'}</p>
        <h4>当前空间可用的模型</h4>
        {data.models.length ? data.models.map(m => <p key={m.id}>{m.name} · {m.model}</p>) : <p>暂无可用模型</p>}
      </details>
      <details className="builtin-section">
        <summary><Eye/>运行记录</summary>
        <p>显示当前用户在此空间最近的 50 条操作。</p>
        {data.activity.length ? data.activity.map((item, i) => <div className="builtin-activity" key={i}>
          <time dateTime={item.createdAt}>{formatDate(item.createdAt)}</time>
          <strong>{actions[item.action] ?? item.action}</strong>
          <span>{statuses[item.status] ?? item.status}</span>
          <small>会话 {item.sessionId}</small>
        </div>) : <p>暂无运行记录</p>}
      </details>
    </article>}
  </section>;
}
