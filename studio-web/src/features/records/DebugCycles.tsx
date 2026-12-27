import { useId, useState, type ReactNode } from 'react';
import { ArrowUpRight, CornerDownLeft, Cpu, Wrench } from 'lucide-react';
import { eventType, type TraceNode } from '@/entries/java/evidence';
import { Button } from '@/shared/ui';
import { debugDuration, debugModel, debugObject, type DebugGraph } from './debugPresentation';
import { agentName, cycleCount, decision, preview, purpose, resultState, stageAfter, stagesFor, type SelectStep } from './debugStages';
import type { DebugData } from './debugApi';

function asText(value: unknown) {
  if (typeof value !== 'string') return JSON.stringify(value,null,2);
  if (/^\s*[{[]/.test(value)) {
    try { return JSON.stringify(JSON.parse(value),null,2); } catch { /* truncated or plain text */ }
  }
  return value;
}

// Keep the full captured request one click away, including model parameters and tool definitions.
function transcript(value: unknown, input: boolean) {
  let record = value;
  if (typeof record === 'string') {
    try { record = JSON.parse(record); } catch { return; }
  }
  const body = debugObject(record);
  const roles: Record<string,string> = {user:'用户',assistant:'助手',tool:'工具',system:'系统'};
  const messages = input ? body.messages : [body];
  if (!Array.isArray(messages)) return;
  const lines = messages.map(message => {
    const item = debugObject(message);
    const calls = item.toolCalls ?? item.tool_calls;
    const text = input ? item.content : item.text;
    const lines = typeof text === 'string' && text ? [asText(text)] : [];
    if (Array.isArray(calls)) for (const entry of calls) {
      const call = debugObject(entry), fn = debugObject(call.function);
      const args = call.argumentsJson ?? fn.arguments;
      lines.push('请求调用 ' + (call.name ?? fn.name ?? '工具') + (args == null ? '' : '\n' + asText(args)));
    }
    if (!lines.length) return;
    return (input && typeof item.role === 'string' ? (roles[item.role] ?? item.role) + ' · ' : '') + lines.join('\n');
  });
  if (lines.length && lines.every(Boolean)) return lines.join('\n\n');
}

function Snapshot({label, content, view}: {label: string; content: ReturnType<typeof preview>; view?: 'request' | 'response'}) {
  const [expanded, setExpanded] = useState(false);
  const [raw, setRaw] = useState(false);
  if (content.value === undefined && !content.truncated) return null;
  const readable = view && transcript(content.value,view === 'request');
  const text = !raw && readable ? readable : asText(content.value);
  const long = text && (text.length > 550 || text.split('\n').length > 7);
  return <section className="od-snapshot">
    <div><strong>{label}</strong>{content.truncated && <small>采集已截断</small>}
      {readable && <button type="button" aria-pressed={raw} onClick={() => setRaw(!raw)}>{raw ? '正文' : 'JSON'}</button>}
      {long && <button type="button" onClick={() => setExpanded(!expanded)} aria-expanded={expanded}
        aria-label={(expanded ? '收起' : '展开') + label}>{expanded ? '收起' : '展开'}</button>}</div>
    {text === undefined ? <p className="od-muted">已达采集上限</p>
      : <pre data-expanded={expanded} tabIndex={long ? 0 : undefined}>{text || '（空字符串）'}</pre>}
  </section>;
}

function Call({node, names, action}: {node: TraceNode; names: Map<string,string>; action?: ReactNode}) {
  const model = node.kind === 'model';
  const choice = decision(node,names);
  const state = resultState(node);
  const input = preview(node,model ? 'request' : 'input');
  const output = preview(node,model ? 'response' : 'output');
  const captured = [input,output].some(v => v.value !== undefined || v.truncated);
  const duration = debugDuration(node);
  const recordedOnly = node.events.some(e => debugObject(e.payload?.capture).timing === 'recorded_only');
  const title = model ? debugModel(node) ?? (purpose(node) === 'action' ? '动作决策' : '模型调用') : node.label;
  return <section className="od-call">
    <header>
      {model ? <Cpu size={15}/> : <Wrench size={15}/>}
      <strong>{title}</strong>
      <span data-state={state}>{state}</span>
      {duration && !recordedOnly && <small>{duration}</small>}
      {recordedOnly && <small>仅落库时间</small>}
      {!captured && !choice && state === '已返回' && <small>此步骤未记录正文</small>}
      {action}
    </header>
    {choice && <p className="od-choice">{choice}</p>}
    {captured && <div className="od-io">
      <Snapshot view={model ? 'request' : undefined} label={model ? '模型输入' : '调用参数'} content={input}/>
      <Snapshot view={model ? 'response' : undefined} label={model ? '模型输出' : '工具返回'} content={output}/>
    </div>}
    {node.events.map(e => e.payload?.studioProgress !== undefined &&
      <Snapshot key={e.id} label="计划更新" content={{value:e.payload.studioProgress,truncated:false}}/>)}
  </section>;
}

// One disclosure per selected step, including its decision and any actual tool calls.
export function StepCalls({nodes, data}: {nodes: TraceNode[]; data: DebugData}) {
  const [open,setOpen] = useState(false);
  const panel = useId();
  const names = new Map(data.run.members?.map(member => [member.key,member.name]));
  const toggle = <button type="button" className="od-raw-toggle" aria-controls={panel}
    aria-expanded={open} onClick={() => setOpen(!open)}>{open ? '收起原始事件' : '原始事件'}</button>;
  const calls = nodes.filter(node => node.kind === 'model' || node.kind === 'tool');
  return <>
    {calls.map((node,i) => <Call key={node.id} node={node} names={names} action={i === 0 ? toggle : undefined}/>)}
    {!calls.length && toggle}
    <div id={panel} hidden={!open} className="od-raw">
      {open && nodes.flatMap(node => node.events).map(event => <section key={event.id}>
        <strong>{eventType(event)}</strong><pre>{asText(event.payload ?? event)}</pre>
      </section>)}
    </div>
  </>;
}

export function DebugCycles({data,graph,agent,stageId,onSelect}: {
  data: DebugData; graph: DebugGraph; agent: TraceNode; stageId?: string; onSelect: SelectStep;
}) {
  const root = graph.root === agent;
  const stages = stagesFor(graph,agent);
  const chosen = stages.find(s => s.node.id === stageId) ?? stages[0];
  const count = cycleCount(stages);
  const parent = graph.parents.get(agent.id);
  const next = !root && stageAfter(graph,agent);
  return <div className="od-cycles">
    {!root && count && stages.length === 1 && <small className="od-muted">{count}</small>}
    {!root && <Snapshot label="委派任务" content={preview(agent,'input')}/>}
    {chosen ? <>
      {stages.length > 1 && <nav className="od-phases" aria-label="当前智能体的执行步骤">
        {!root && count && <small>{count}</small>}
        {stages.map(stage => <button key={stage.node.id} title={stage.title} type="button" aria-pressed={stage === chosen}
          onClick={() => onSelect(agent.id,stage.node.id)}>
          {stage.title}{stage.child && ' · ' + agentName(stage.child)}
        </button>)}
      </nav>}
      <div className="od-phase" key={chosen.node.id}>
        {chosen.node.kind === 'output' && <Snapshot label="消息" content={preview(chosen.node,'output')}/>}
        {chosen.child && <section className="od-transfer">
          <header><strong>{agentName(chosen.child)}</strong>
            <Button variant="outline" size="sm" onClick={() => onSelect(chosen.child!.id)}>查看成员执行<ArrowUpRight size={14}/></Button>
          </header>
          <div className="od-io">
            <Snapshot label="委派任务" content={preview(chosen.child,'input')}/>
            <Snapshot label="成员返回" content={preview(chosen.child,'output')}/>
          </div>
        </section>}
        <StepCalls data={data} nodes={[chosen.node,...chosen.parts]}/>
      </div>
    </> : <p className="od-muted" role="status">{data.pending === 'steps' ? '正在读取处理步骤…' : '暂无执行步骤'}</p>}
    {root && graph.unassigned.length > 0 && <nav className="od-phases" aria-label="归属不明的步骤">
      <small>归属不明</small>
      {graph.unassigned.map(item => <button type="button" key={item.id} onClick={() => onSelect(item.id)}>{item.label}</button>)}
    </nav>}
    {!root && <section className="od-return">
      <Snapshot label="成员回复" content={preview(agent,'output')}/>
      {parent && next && <Button size="sm" variant="outline" onClick={() => onSelect(parent.id,next)}>
        <CornerDownLeft size={14}/>查看{parent === graph.root ? '主' : '上级'}智能体下一步
      </Button>}
    </section>}
  </div>;
}
