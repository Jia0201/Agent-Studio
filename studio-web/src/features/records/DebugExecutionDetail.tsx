import { conversationFailure, failureMessage } from '@/features/agents/lib/conversationFailure';
import { ErrorMessage } from '@/shared/ui';
import { ChevronRight } from 'lucide-react';
import type { Event } from '@/entries/java/api';
import { eventType, type TraceNode } from '@/entries/java/evidence';
import { MarkdownMessage } from '@/shared/ui/MarkdownMessage';
import { AgentStatusBadge } from '@/features/agents/components/AgentState';
import type { DebugData } from './debugApi';
import { debugDuration, debugModel, debugObject, debugText, type DebugGraph } from './debugPresentation';

const json = (value: unknown) => value === undefined ? '未采集' : JSON.stringify(value, null, 2);
const firstDefined = (...values: unknown[]) => values.find(value => value !== undefined);

function eventReply(event: Event) {
  const payload = debugObject(event.payload), frame = debugObject(payload.frameworkEvent);
  const reply = debugText(payload.output, payload.text, frame.output, frame.text, event.content);
  return /^(agent\.(message|child_message|output\.completed|instance\.completed)|span\.agent\.end)$/.test(eventType(event))
    ? reply : undefined;
}

function stepTitle(node: TraceNode) {
  if (node.kind === 'model') return debugModel(node) ?? node.label;
  if (node.kind === 'tool' && node.label === 'studio_plan') return '计划与决策';
  return node.label;
}

function StepContent({node}: {node: TraceNode}) {
  return <div className="od-step__content">
    {node.events.map(event => {
      const payload = debugObject(event.payload), frame = debugObject(payload.frameworkEvent);
      const request = firstDefined(payload.request, payload.finalRequest, frame.request,
        payload.arguments, payload.input, frame.input);
      const response = firstDefined(payload.response, frame.response, payload.result, frame.result, payload.output);
      const reply = eventReply(event) ?? debugText(payload.studioReply);
      const decision = payload.studioProgress;
      return <section key={String(event.id) + ':' + event.seq}>
        <header className="od-event-type">{eventType(event)}
          {debugObject(payload.capture).timing === 'recorded_only' && <small>仅落库时间</small>}
        </header>
        {request !== undefined && <div><strong>{node.kind === 'model' ? '实际模型请求' : '调用输入'}</strong><pre>{json(request)}</pre></div>}
        {response !== undefined && <div><strong>{node.kind === 'model' ? '实际模型响应' : '调用结果'}</strong><pre>{json(response)}</pre></div>}
        {decision !== undefined && <div><strong>计划更新</strong><pre>{json(decision)}</pre></div>}
        {reply && <div><strong>回复内容</strong><MarkdownMessage text={reply}/></div>}
        {request === undefined && response === undefined && decision === undefined && !reply
          ? <pre>{json(event.payload ?? event)}</pre>
          : <details className="od-secondary"><summary>事件原文</summary><pre>{json(event.payload ?? event)}</pre></details>}
      </section>;
    })}
  </div>;
}

export function DebugExecutionDetail({ data, graph, node }: {
  data: DebugData;
  graph: DebugGraph;
  node: TraceNode;
}) {
  const isRoot = node.id === graph.root.id;
  const failure = isRoot && conversationFailure(data.run);
  const connected = new Set<string>([node.id]);
  const pending = [node.id];
  for (let index = 0; index < pending.length; index++) {
    for (const child of graph.children.get(pending[index]) ?? []) {
      if (connected.has(child)) continue;
      connected.add(child);
      pending.push(child);
    }
  }

  const steps = graph.nodes.filter(item => item !== graph.final && (isRoot
    ? item.id !== node.id : connected.has(item.id)));
  const models = [...new Set(steps.filter(item => item.kind === 'model').flatMap(item => debugModel(item) ?? []))];
  const output = isRoot || node.id === graph.final?.id ? data.run.result?.text :
    [...node.events, ...steps.filter(item => item.kind === 'output' && item !== node)
      .flatMap(item => item.events)].map(eventReply).filter(Boolean).at(-1);

  return <section className="od-inspection" aria-label="选中节点详情">
    <header className="od-detail-head">
      <div>
        <h2>{stepTitle(node)}</h2>
        {isRoot && <span>{data.evidence?.configuration.definition.name ?? data.run.presentation?.name}</span>}
      </div>
      {isRoot && <AgentStatusBadge status={data.run.status}/>}
    </header>
    <dl className="od-facts">
      <div><dt>调用模型</dt><dd>{models.length ? models.join('、') : data.pending === 'steps' ? '读取中…' : '未采集'}</dd></div>
      <div><dt>耗时</dt><dd>{debugDuration(node) ?? '未采集'}</dd></div>
    </dl>

    {isRoot && <section className="od-input">
      <h3>本轮提问</h3>
      {data.run.capture?.input === 'not_captured' ? <p className="od-muted">未采集</p>
        : data.run.input ? <MarkdownMessage text={data.run.input}/> : <p className="od-muted">提问为空</p>}
    </section>}

    <h3>处理步骤</h3>
    {steps.length ? <ol className="od-steps">
      {steps.map((step, index) => <li key={step.id}>
        <details open={!isRoot && step.id === node.id ? true : undefined}>
          <summary className="od-row">
            <span className="od-step__number">{index + 1}</span>
            <strong>{stepTitle(step)}</strong>
            {isRoot && !connected.has(step.id) && <small>调用关系未采集</small>}
            <small>{debugDuration(step) ?? '耗时未采集'}</small>
            <ChevronRight size={15} aria-hidden="true"/>
          </summary>
          <StepContent node={step}/>
        </details>
      </li>)}
    </ol> : data.pending === 'steps' ? <p className="od-muted" role="status">正在读取处理步骤…</p>
      : <p className="od-muted">暂无已采集的处理步骤。</p>}

    <section className="od-output">
      <h3>{isRoot ? '最终回复' : '输出内容'}</h3>
      {output === undefined ? <p className="od-muted">未采集</p>
        : output ? <MarkdownMessage text={output}/> : <p className="od-muted">回复为空</p>}
    </section>
    {failure && <ErrorMessage message={failureMessage(failure)} />}
    <details className="od-secondary">
      <summary>执行技术标识</summary>
      <dl className="od-facts">
        <div><dt>Run ID</dt><dd>{data.run.id}</dd></div>
        <div><dt>Attempt ID</dt><dd>{data.run.capture?.attempt === 'not_captured' ? '未采集' : data.run.attemptId ?? '未采集'}</dd></div>
        {node.callId && <div><dt>调用 ID</dt><dd>{node.callId}</dd></div>}
      </dl>
    </details>
    <details className="od-secondary">
      <summary>固定配置与原始事件</summary>
      {data.pending && <p className="od-muted" role="status">正在读取固定配置与原始事件…</p>}
      {data.evidence && <pre>{json(data.evidence.configuration)}</pre>}
      {data.pending !== 'steps' && <pre>{json(data.events)}</pre>}
    </details>
  </section>;
}
