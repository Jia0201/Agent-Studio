import { useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { mineEvalSuiteFromTraces, saveEvalSuite } from '@/features/agents/eval/client';
import type { OtelTraceSummary } from '@/features/records/observability/client';
import { StudioQueryError } from '@/shared/ui';
import { obsFetch, workbenchScope } from '@/shared/api/workbenchServices';
import { DirectoryPagination, defaultPageSize } from '@/shared/ui/DirectoryPagination';

const builderId = 'studio-internal-builder-v2';

export type TraceChoice = {
  id: string;
  turn?: { question: string; answer: string };
};

function preview(value: unknown) {
  return typeof value === 'string' ? value.trim() : '';
}

function choice(trace: OtelTraceSummary): TraceChoice | undefined {
  const id = trace.trace_id;
  if (trace.agent_id !== builderId) return preview(trace.input_preview) && preview(trace.output_preview) ? {id} : undefined;
  const question = preview(trace.input_preview);
  const answer = preview(trace.output_preview);
  if (trace.status === 'ok' && trace.service_name === 'studio-agent-java' && trace.root_span_name === 'invoke_agent'
    && /^[a-f0-9]{32}$/.test(id) && question && answer) return {id, turn:{question, answer}};
}

// Evaluation replay has no turn secret. Only explicitly selected, already redacted public turns
// can be submitted by a workspace member as editable examples for the chosen target.
export function createTraceSuite(applicationId: string, name: string, selected: TraceChoice[], key: string) {
  if (!selected.some(item => item.turn)) return mineEvalSuiteFromTraces({
    application_id:applicationId, suite_name:name, trace_ids:selected.map(item => item.id),
  },key);
  return saveEvalSuite({idempotencyKey:key, payload:{
    application_id:applicationId, name, description:'从首页创建助手的脱敏问答提取，请核对参考回答。',
    default_graders:[
      {name:'Response Match', type:'response_match', threshold:0.5},
      {name:'Safety Guardrail', type:'safety_guardrail', threshold:1},
    ],
    cases:selected.map(({id, turn}, index) => {
      if (!turn) throw new Error('首页创建助手和普通链路请分别生成评测集。');
      return {
        id:'trace-case-' + (index + 1), name:'首页创建助手 · ' + (index + 1),
        source_trace_id:id, input:turn.question, expected_text:turn.answer,
        must_call:[], must_not_call:[], expected_trajectory:[], trajectory_match_mode:'IN_ORDER',
        expected_outcome:{}, rubrics:[], tags:['trace-mined', 'agent-builder'],
      };
    }),
  }});
}

export function TracePicker({applicationId, selected, onChange, busy}: {
  applicationId: string;
  selected: TraceChoice[];
  onChange: (next: TraceChoice[]) => void;
  busy: boolean;
}) {
  const [builder, setBuilder] = useState(false);
  const [page, setPage] = useState(1);
  const [size, setSize] = useState(defaultPageSize);
  const traces = useQuery({
    queryKey:['eval-center-mine-traces', ...workbenchScope(useQueryClient()), applicationId, builder, size, page],
    queryFn:async () => {
      const query = new URLSearchParams({limit:String(size), offset:String((page - 1) * size)});
      const source = builder ? builderId : applicationId;
      query.set('agent_id', source);
      const result = await obsFetch<{items:OtelTraceSummary[]; total:number}>('/v1/traces?' + query);
      if (!Array.isArray(result?.items) || !Number.isSafeInteger(result.total) || result.total < 0 ||
          result.items.length > size || result.items.some(t => !t?.trace_id || t.agent_id !== source))
        throw new Error('链路列表读取失败，请重新加载。');
      return result;
    },
    retry:false, gcTime:0,
  });
  const selectedBuilder = !!selected[0]?.turn;
  return <>
    <label className="evalc-trace-pick-row">
      <input type="checkbox" aria-label="仅首页创建助手" checked={builder} disabled={busy}
        onChange={event => {setBuilder(event.target.checked); setPage(1); onChange([]);}}/>
      仅首页创建助手
    </label>
    <div className="evalc-trace-pick-list" key={page}>
      {traces.isPending ? '正在读取链路…' : traces.isError ?
        <StudioQueryError error={traces.error} busy={traces.isFetching} retry={() => traces.refetch()}/> :
        !traces.data.items.length ? '当前空间暂无匹配链路。' : traces.data.items.map(trace => {
          const item = choice(trace);
          const home = trace.agent_id === builderId;
          const mixed = selected.length > 0 && home !== selectedBuilder;
          const checked = selected.some(row => row.id === trace.trace_id);
          return <label key={trace.trace_id} className="evalc-trace-pick-row">
            <input type="checkbox" checked={checked} disabled={busy || mixed || !item}
              onChange={event => item && onChange(event.target.checked ?
                [...selected, item] : selected.filter(row => row.id !== trace.trace_id))}/>
            <span>{home ? '首页创建助手' : trace.agent_name || trace.root_span_name} · {preview(trace.input_preview) || trace.trace_id}
              {!item && <small> · 未采集完整问答</small>}
              {mixed && <small> · 请与已选来源分开提取</small>}
              <small className="evalc-answer">回复　{preview(trace.output_preview) || '未采集回复'}</small>
              <small>{trace.trace_id}</small>
            </span>
          </label>;
        })}
    </div>
    {traces.isSuccess && <DirectoryPagination label="链路" page={page} pageSize={size} total={traces.data.total}
      onPage={setPage} onPageSize={value => {setPage(1); setSize(value);}} loading={busy || traces.isFetching}/>}
    {selectedBuilder && <p>所选脱敏问答将作为评测样本共享给当前空间成员。</p>}
  </>;
}
