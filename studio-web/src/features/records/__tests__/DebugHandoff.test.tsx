// @vitest-environment jsdom
import { act, useState } from 'react';
import { createRoot } from 'react-dom/client';
import { expect, it, vi } from 'vitest';
import { DebugExecutionGraph } from '../DebugExecutionGraph';
import { DebugExecutionDetail } from '../DebugExecutionDetail';
import { debugGraph } from '../debugPresentation';
import { decision, preview, resultState, stageAfter, stagesFor, type SelectStep } from '../debugStages';
import { debugTraceNodes } from '../debugTraceNodes';
import { handoffFixture } from './debugHandoffFixture';

it('follows the member instance, its own loops and tool result, then the real next routing decision and final answer', async () => {
  const data = handoffFixture();
  const graph = debugGraph(data.run, data.events);
  const plan = stagesFor(graph,graph.root);
  expect(plan.map(s => s.title)).toEqual(['制定计划','选择智能体','选择智能体','汇总回复']);
  const first = plan[1].child!;
  expect(stagesFor(graph,first).map(s => s.parts.map(n => n.kind))).toEqual([['model','tool'],[]]);
  expect(stagesFor(graph,plan[2].child!).map(s => s.iteration)).toEqual([1]);
  const host = document.createElement('div');
  const root = createRoot(host);
  function View() {
    const [selection, setSelection] = useState<{id:string;stage?:string}>({id:graph.root.id});
    const onSelect: SelectStep = (id,stage) => setSelection({id,stage});
    const node = graph.nodes.find(n => n.id === selection.id)!;
    return <><DebugExecutionGraph graph={graph} selected={node} stage={selection.stage} onSelect={onSelect}/>
      <DebugExecutionDetail key={node.id} graph={graph} data={data} node={node} stageId={selection.stage} onSelect={onSelect}/></>;
  }
  const click = (label:string) => act(async () => {
    const target = [...host.querySelectorAll('button')].find(el => el.textContent?.includes(label));
    expect(target,label).toBeDefined();
    target!.click();
  });
  const details = () => host.querySelector('.od-cycles')!.textContent!;
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT',true);
  try {
    await act(async () => root.render(<View/>));
    expect([...host.querySelectorAll('.od-graph-node strong')].map(n=>n.textContent)).toEqual([
      '主智能体','订单助手','交回主智能体','售后助手','交回主智能体','最终回复',
    ]);
    expect(host.querySelector('.od-graph')?.textContent).not.toMatch(/模型调用|check_order/);
    await click('订单助手');
    expect(host.querySelectorAll('.od-raw-toggle')).toHaveLength(1);
    expect(host.querySelectorAll('.od-call')).toHaveLength(3);
    expect(details()).toContain('2 次 ReAct');
    expect(details()).toContain('选择工具 check_order');
    expect(details()).toContain('daysSinceDelivery');
    await click('ReAct 2');
    expect(details()).not.toContain('Tool Call');
    expect(details()).toContain('查询结果为已签收 1 天');
    await click('查看主智能体下一步');
    expect(details()).toContain('选择智能体 售后助手');
    await click('查看成员执行');
    expect(details()).toContain('1 次 ReAct');
    expect(details()).toContain('上一步结果');
    await click('查看主智能体下一步');
    expect(host.querySelector('.od-phases [aria-pressed=true]')?.textContent).toContain('汇总回复');
    await click('最终回复');
    expect(host.querySelector('.od-output')?.textContent).toContain('申请售后');
  } finally {
    await act(async () => root.unmount());
    vi.unstubAllGlobals();
  }
});

it('pairs out-of-order tool returns by call and member, never by the common reply', () => {
  const tool = (seq:string, type:string, toolCallId:string, instanceId='a') => ({
    id:seq,seq,type,instanceId,payload:{reply_id:'shared',toolCallId,debugDetails:{output:type==='tool.result'?seq:undefined}},
  });
  const calls = debugTraceNodes([tool('1','tool.call','same'),tool('2','tool.call','other'),
    tool('3','tool.call','same','b'),tool('4','tool.result','same','b'),tool('5','tool.result','other')]);
  expect(calls.map(c=>preview(c,'output').value)).toEqual([undefined,'5','4']);
  expect(resultState(calls[0])).toBe('未收到结果');
});

it('does not fabricate a handoff or a successful tool invocation', () => {
  const {run,events} = handoffFixture();
  const graph = debugGraph({...run,result:null},events.slice(0,events.findIndex(e => e.type==='agent.instance.completed')+1));
  const child = stagesFor(graph,graph.root)[1].child!;
  expect(stageAfter(graph,child)).toBeUndefined();
  const action = stagesFor(graph,child)[0].parts[0];
  action.events[1].payload!.selection = 'RETHINK';
  expect(decision(action,new Map())).toContain('本次未执行工具');
});

it('keeps repeated delegations separate even with only instance IDs and one shared reply', () => {
  const {run,events} = handoffFixture();
  for (const event of events) {
    delete event.payload!.span_id;
    if (event.payload?.member_key) event.payload.member_key = 'orders';
  }
  const graph = debugGraph(run,events);
  const members = graph.nodes.filter(n => n.label === '订单助手');
  expect(members.map(n=>stagesFor(graph,n).length)).toEqual([2,1]);
  expect(preview(members[0],'output').value).toContain('昨天签收');
  expect(preview(members[1],'output').value).toContain('七天内');
});

it('keeps missing, duplicated or conflicting member evidence out of the main agent', () => {
  const {run,events} = handoffFixture();
  const start = events.findIndex(e => e.type === 'agent.instance.started');
  const missing = events.filter(e => !e.type?.startsWith('agent.instance'));
  const repeated = [...events.slice(0,start + 1),{...events[start],id:'duplicate'},...events.slice(start + 1)];
  const conflicting = events.map(e => e.type === 'agent.instance.completed'
    ? {...e,payload:{...e.payload,member_key:'other'}} : e);
  for (const sample of [missing,repeated,conflicting]) {
    const graph = debugGraph(run,sample);
    expect(stagesFor(graph,graph.root).some(s => s.node.events[0].payload?.member_instance_id)).toBe(false);
    expect(graph.unassigned.some(n => n.kind === 'model')).toBe(true);
    expect(graph.unassigned.every(n => graph.nodes.includes(n))).toBe(true);
    expect(graph.unassigned.filter(n => n.kind === 'agent').every(n => n.events.length === 1)).toBe(true);
    expect(graph.returns.size).toBe(sample === repeated ? 1 : 0);
  }
});

it('requires a completed member before returning and never promotes unknown tool results to success', () => {
  const {run,events} = handoffFixture();
  const graph = debugGraph(run,events.filter(e => e.type !== 'agent.instance.completed')
    .map(e => e.type === 'tool.result' ? {...e,payload:{...e.payload,status:'unknown'}} : e));
  expect(stageAfter(graph,graph.nodes.find(n => n.label === '订单助手')!)).toBeUndefined();
  expect(resultState(graph.nodes.find(n => n.kind === 'tool')!)).toBe('结果未知');
});

it('does not assign a late result to a reused tool call ID from another ReAct request', () => {
  const {events} = handoffFixture();
  const start = events.find(e => e.type === 'tool.call')!;
  const end = events.find(e => e.type === 'tool.result')!;
  const calls = debugTraceNodes([start,{...end,payload:{...end.payload,execution_request_id:'other'}}]);
  expect(calls).toHaveLength(2);
  expect(resultState(calls[0])).toBe('未收到结果');
  expect(preview(calls[0],'output').value).toBeUndefined();
});

it('keeps only matching private details on the selected projected event', async () => {
  const { projectedDebugEvents } = await import('../debugApi');
  const {run} = handoffFixture();
  const base = {
    schemaVersion:'agent-event/0.1.0' as const, eventType:'tool.result', eventId:'e1', runId:run.id,
    sourceId:'runtime', sourceEventId:'e1', sourceSeq:'1', occurredAt:run.createdAt,
    completeness:'partial' as const, payload:{run_id:run.id,debugDetails:{output:'ok'}},
  };
  const [valid,wrongRun,wrongType,redacted] = projectedDebugEvents([
    base, {...base,payload:{...base.payload,run_id:'other'}}, {...base,eventType:'tool.call'},
    {...base,completeness:'redacted'},
  ],run.id);
  expect(valid.payload?.debugDetails).toEqual({output:'ok'});
  for (const event of [wrongRun,wrongType,redacted]) {
    expect(event.payload).not.toHaveProperty('debugDetails');
    expect(event.type).toBeDefined();
  }
});

it('links a nested delegate back to the agent that requested it', async () => {
  const {run, events} = handoffFixture();
  const index = events.findIndex(e => e.type === 'model.call.started' && e.payload?.request_id === 'report-1');
  const ref = events[index];
  events.splice(index,0,...['span.agent.start','span.agent.end'].map((type,i) => ({
    ...ref, type, id:'peer-' + i, payload:{member_key:'物流助手', member_instance_id:'peer',
      parent_span_id:'instance-1', span_id:'peer', status:i ? 'succeeded' : undefined},
  })));
  const graph = debugGraph(run,events.map((event,i)=>({...event,seq:String(i+1)})));
  const first = stagesFor(graph,graph.root)[1].child!;
  const nested = stagesFor(graph,first).find(s=>s.child)!.child!;
  const target = stageAfter(graph,nested);
  expect(target).toBeTruthy();
  expect(graph.parents.get(nested.id)).toBe(first);
  expect(graph.returns.get(nested.id)?.iteration).toBe(2);
  const host = document.createElement('div');
  const root = createRoot(host);
  const onSelect = vi.fn();
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
  try {
    await act(async () => root.render(<DebugExecutionGraph graph={graph} selected={nested} onSelect={onSelect}/>));
    expect(host.querySelectorAll('.od-edge')).toHaveLength(7);
    const buttons = [...host.querySelectorAll('button')];
    expect(buttons.map(n=>n.querySelector('strong')?.textContent)).toEqual([
      '主智能体','订单助手','物流助手','交回订单助手','交回主智能体','售后助手','交回主智能体','最终回复',
    ]);
    buttons[3].click();
    expect(onSelect).toHaveBeenCalledWith(first.id,target);
  } finally {
    await act(async () => root.unmount());
    vi.unstubAllGlobals();
  }
});
