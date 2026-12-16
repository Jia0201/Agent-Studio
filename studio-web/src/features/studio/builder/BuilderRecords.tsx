import { ChevronRight, CircleCheck, LoaderCircle } from 'lucide-react';
import type { BuilderRecord, Turn } from './session';

const completed = {
  accepted:'已受理需求', catalog:'已读取当前空间可用资源', runtime:'已核对创建助手会话',
  submitted:'已提交运行请求', model:'已调用模型', reply:'已收到完整回复',
  sandbox_closed:'已确认隔离会话关闭', validated:'已校验配置建议',
};
const running = {
  accepted:'正在核对配置和资源', catalog:'正在准备运行会话', runtime:'正在提交运行请求',
  submitted:'正在等待模型回复', model:'正在等待模型回复', reply:'正在校验配置建议',
  sandbox_closed:'正在校验配置建议', validated:'正在同步会话',
};
const labels = { models:'模型', skills:'Skills', mcp:'MCP', memory:'记忆' };
const clock = new Intl.DateTimeFormat('zh-CN', {hour:'2-digit',minute:'2-digit',second:'2-digit',hour12:false});

function details(record: BuilderRecord) {
  if (record.step === 'runtime' && record.environment === 'sandbox' && record.runner === 'harness')
    return '已确认整会话隔离';
  if (record.step === 'runtime' && record.environment === 'execution' && record.runner === 'harness')
    return '已确认仅执行时隔离';
  if (record.step !== 'catalog') return '';
  return (Object.keys(labels) as (keyof typeof labels)[]).filter(k => record[k] !== undefined)
    .map(k => labels[k] + ' ' + record[k]).join(' · ');
}

export function BuilderRecords({ records, turn, replying }: {
  records?: BuilderRecord[]; turn?: Turn; replying?: boolean;
}) {
  if (!records?.length) return null;
  const step = records[records.length - 1].step;
  const environment = records.find(r => r.step === 'runtime' && r.runner === 'harness' &&
    (r.environment === 'sandbox' || r.environment === 'execution'))?.environment;
  const live = step === 'reply' && environment === 'sandbox' ? '正在确认隔离会话关闭' :
    step === 'reply' && environment === 'execution' ? '正在确认网关会话关闭' :
    replying && (step === 'submitted' || step === 'model') ? '正在生成回复' : running[step];
  return <details className="ab-records" open={!turn}>
    <summary>
      <ChevronRight aria-hidden="true"/>执行记录 · {records.length}
      {!turn && <span role="status"><LoaderCircle aria-hidden="true"/>{live}</span>}
    </summary>
    <ol>
      {records.map(record => {
        const extra = details(record);
        return <li key={record.step}>
          <CircleCheck aria-hidden="true"/>
          <span>{record.step === 'sandbox_closed' && environment === 'execution'
            ? '已确认网关会话关闭' : completed[record.step]}{extra && <small>{extra}</small>}</span>
          <time dateTime={record.at}>{clock.format(new Date(record.at))}</time>
        </li>;
      })}
    </ol>
    {turn && <footer>
      {turn.environment === 'agentscope' && <div>AgentScope · 原生服务</div>}
      {turn.runner === 'harness' && turn.environment === environment && environment &&
        <div>AgentScope Harness · {environment === 'execution' ? '仅执行时隔离' : '整会话隔离'}</div>}
      {turn.tools && <div>{turn.tools.length ? '已调用工具 · ' + turn.tools.join('、') : '本轮未调用业务工具'}</div>}
      {turn.scripts && <div>{turn.scripts.length ? '已执行脚本 · ' + turn.scripts.join('、') : '本轮未执行脚本'}</div>}
    </footer>}
  </details>;
}
