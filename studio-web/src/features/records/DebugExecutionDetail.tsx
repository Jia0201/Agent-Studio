import { conversationFailure, failureMessage } from '@/features/agents/lib/conversationFailure';
import { ErrorMessage } from '@/shared/ui';
import type { TraceNode } from '@/entries/java/evidence';
import { MarkdownMessage } from '@/shared/ui/MarkdownMessage';
import type { DebugData } from './debugApi';
import { DebugCycles, StepCalls } from './DebugCycles';
import { preview, type SelectStep } from './debugStages';
import type { DebugGraph } from './debugPresentation';

export function DebugExecutionDetail({ data, graph, node, stageId, onSelect }: {
  stageId?: string;
  onSelect: SelectStep;
  data: DebugData;
  graph: DebugGraph;
  node: TraceNode;
}) {
  const isRoot = node === graph.root;
  const final = node === graph.final;
  const failure = isRoot && conversationFailure(data.run);
  const output = isRoot || final ? data.run.result?.text : node.kind === 'output' ? preview(node,'output').value : undefined;
  return <section className="od-inspection" aria-label="选中节点详情">
    {isRoot && data.run.capture?.input !== 'not_captured' && data.run.input && <section className="od-input">
      <h3>本轮提问</h3>
      <MarkdownMessage text={data.run.input}/>
    </section>}
    {node.kind === 'agent'
      ? <DebugCycles data={data} graph={graph} agent={node} stageId={stageId} onSelect={onSelect}/>
      : !final && <StepCalls nodes={[node]} data={data}/>}
    {isRoot && !!data.builderChanges?.length && <section className="od-output">
      <h3>草稿变更</h3>
      {data.builderChanges.map((line,index) => <div key={index}>{line}</div>)}
    </section>}
    {typeof output === 'string' && <section className="od-output">
      <h3>{isRoot || final ? '最终回复' : '输出内容'}</h3>
      {output ? <MarkdownMessage text={output}/> : <p className="od-muted">回复为空</p>}
    </section>}
    {failure && <ErrorMessage message={failureMessage(failure)} />}
  </section>;
}
