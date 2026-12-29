import { Brain, ChevronRight, CircleAlert, LoaderCircle, MessageSquare, Wrench } from 'lucide-react';
import type {BuilderAgentStep as AgentStep} from '@agent-studio/contracts/skill-workspace';

type RecordTime = {step: string; at: string};
const toolNames = {
  studio_read_text: '读取文件', studio_write_text: '写入文件', load_skill_through_path: '加载 Skill',
  studio_list_skills: '查询 Skills', studio_list_mcp: '查询 MCP',
  studio_list_cards: '查询已发布卡片', studio_list_knowledge: '查询知识库',
  studio_list_prompts: '查询提示词模板', studio_list_models: '查询模型',
};
const clock = new Intl.DateTimeFormat('zh-CN', {hour:'2-digit',minute:'2-digit',second:'2-digit',hour12:false});
type Row = {id: string; at: string; label: string; icon: typeof Brain; failed?: boolean};

function execution(records: RecordTime[], steps: AgentStep[], replying: boolean) {
  const rows: Row[] = [];
  let live = '等待执行';
  let afterTool = false;
  for (const {seq: id, kind, tool, iteration, at, failed} of steps) {
    const name = tool && toolNames[tool];
    if (kind === 'model_start') {
      const loop = iteration && iteration > 1 ? `第 ${iteration} 轮循环 · ` : afterTool ? '继续循环 · ' : '';
      rows.push({id, at, label: loop + '模型思考', icon: Brain});
      live = loop + '正在思考';
      afterTool = false;
    } else if (kind === 'tool_start') {
      rows.push({id, at, label: '调用工具 · ' + name, icon: Wrench});
      live = '正在调用工具 · ' + name;
    } else {
      if (failed) rows.push({id, at, label: name ? '工具调用失败 · ' + name : '模型调用失败', icon: CircleAlert, failed});
      else if (kind === 'tool_end') rows.push({id, at, label: '收到工具结果 · ' + name, icon: Wrench});
      else if (!rows.length) rows.push({id, at, label: '收到模型返回', icon: Brain});
      afterTool = kind === 'tool_end';
      live = '等待下一步';
    }
  }
  // Older receipts prove a model call, but not how many iterations it ran.
  if (!steps.length) {
    for (const {step, at} of records) {
      if (step === 'model') {
        rows.push({id: step, at, label: '模型调用', icon: Brain});
        live = '等待模型回复';
      }
      const name = step === 'load_skill' ? toolNames.load_skill_through_path :
        step === 'read_text' ? toolNames.studio_read_text : step === 'write_text' ? toolNames.studio_write_text : undefined;
      if (name) {
        rows.push({id: step, at, label: '调用工具 · ' + name, icon: Wrench});
        live = '等待下一步';
      }
    }
  }
  const reply = records.find(r => r.step === 'reply');
  if (reply) {
    rows.push({id: 'reply', at: reply.at, label: '收到回复', icon: MessageSquare});
    live = '已收到回复';
  } else if (replying && steps.at(-1)?.kind !== 'tool_start') live = '正在接收回复';
  return {rows, live};
}

export function BuilderExecution({records = [], steps = [], replying = false, finished, recovering, paused}: {
  records?: RecordTime[]; steps?: AgentStep[]; replying?: boolean; finished: boolean;
  recovering?: boolean; paused?: boolean;
}) {
  const {rows, live} = execution(records, steps, replying);
  if (!rows.length) return finished || paused ? null : <p role="status">{recovering ? '正在执行…' : live}</p>;
  return <details className="ab-records" open={!finished}>
    <summary>
      <ChevronRight aria-hidden="true"/>执行步骤 · {rows.length}
      {paused && <span>等待核对结果</span>}
      {!finished && !paused && <span role="status"><LoaderCircle aria-hidden="true"/>{live}</span>}
    </summary>
    <ol>
      {rows.map(({id, at, label, icon: Icon, failed}) =>
        <li key={id} className={failed ? 'ab-step-failed' : 'ab-step'}>
          <Icon aria-hidden="true"/>
          <span>{label}</span>
          {Number.isFinite(Date.parse(at)) && <time dateTime={at}>{clock.format(new Date(at))}</time>}
        </li>)}
    </ol>
  </details>;
}
