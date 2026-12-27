import { useState } from 'react';
import { PasteCases, useCasePage } from './CaseRows';
import { ArrowLeft, Plus } from 'lucide-react';
import { Button, Select } from '@/shared/ui';
import { useEditorGuard } from '@/features/studio/useNavigationGuard';
import { errorText } from '@/shared/api/client';
import { clientUuid } from '@/shared/lib/uuid';
import {
  saveEvalSuite, type EvalCaseItem, type EvalSuiteRecord, type GraderSpec, type TrajectoryMatchMode,
} from '@/features/agents/eval/client';

function newCase(index: number): EvalCaseItem {
  return {
    id: 'case_' + clientUuid(), tags: ['manual'], name: '用例 ' + index, input: '', expected_text: '',
    must_call: [], must_not_call: [], expected_trajectory: [], trajectory_match_mode: 'IN_ORDER',
    expected_outcome: {}, rubrics: [],
  };
}

// Keep the raw separators while typing, including a trailing comma or newline.
function draftCase(item: EvalCaseItem) {
  return {
    item, trajectory: item.expected_trajectory.map(t => t.name).join(', '),
    required: item.must_call.join(', '), forbidden: item.must_not_call.join(', '),
    criteria: item.rubrics.join('\n'),
  };
}
type DraftCase = ReturnType<typeof draftCase>;

function splitList(text: string, separator = /[,，]/) {
  return text.split(separator).map(s => s.trim()).filter(Boolean);
}
function toCase(draft: DraftCase): EvalCaseItem {
  const { item } = draft;
  const calls = [...item.expected_trajectory];
  return {
    ...item,
    ...(item.context_queries ? {context_queries:item.context_queries.map(q=>q.trim()).filter(Boolean)} : {}),
    expected_trajectory: splitList(draft.trajectory).map(name => {
      const index = calls.findIndex(t => t.name === name);
      return index < 0 ? { name } : calls.splice(index, 1)[0];
    }),
    must_call: splitList(draft.required), must_not_call: splitList(draft.forbidden),
    rubrics: splitList(draft.criteria, /\n/),
  };
}

const defaults: GraderSpec[] = [
  { name: 'safety_guardrail', type: 'safety_guardrail', threshold: 1 },
  { name: 'efficiency_budget', type: 'efficiency_budget', threshold: 1, params: { max_latency_ms: 10000, forbid_tool_loops: true } },
];

export function AgentSuiteEditor({ suite, applicationId, applicationName, onSaved, onClose }: {
  suite?: EvalSuiteRecord;
  applicationId: string;
  applicationName: string;
  onSaved: (saved: EvalSuiteRecord) => void;
  onClose: () => void;
}) {
  const graders = suite?.default_graders ?? defaults;
  const budget = graders.find(item => item.type === 'efficiency_budget');
  const initialLatency = String(budget?.params?.max_latency_ms ?? '');
  const [latency, setLatency] = useState(initialLatency);
  const [name, setName] = useState(suite?.name ?? '');
  const [cases, setCases] = useState(() => (suite?.cases.length ? suite.cases : [newCase(1)]).map(draftCase));
  const page = useCasePage(cases.length,'编辑用例');
  const [key, setKey] = useState(() => clientUuid());
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [dirty, setDirty] = useState(false);
  const { requestLeave, guard } = useEditorGuard(dirty);
  function close() {
    if (!busy) requestLeave(onClose);
  }
  function change() {
    setError('');
    setDirty(true);
    setKey(clientUuid());
  }
  function patch(index: number, next: Partial<DraftCase>) {
    change();
    setCases(current => current.map((c, i) => i === index ? { ...c, ...next } : c));
  }

  async function save() {
    if (busy) return;
    if (!applicationId) return setError('请先选择所属智能体。');
    if (!name.trim()) return setError('请填写评测集名称。');
    const items = cases.map(toCase);
    if (items.some(c=>c.context_queries && (c.context_queries.length>20 || c.context_queries.some(q=>q.length>4000))))
      return setError('每条用例最多 20 轮前序问题，每轮最多 4000 字。');
    const invalid = items.findIndex(item => !item.input?.trim() || !item.name.trim());
    if (invalid >= 0) return setError('请填写用例 ' + (invalid + 1) + ' 的名称和用户输入。');
    if (items.some(item => item.must_call.some(tool => item.must_not_call.includes(tool)))) {
      return setError('同一工具不能同时设为必调和禁调。');
    }
    if (latency && (!/^\d+$/.test(latency) || !Number.isSafeInteger(Number(latency)) || Number(latency) < 1)) {
      return setError('最大延迟请填写正整数毫秒数，或留空。');
    }
    // Only the exposed budget field changes. Never replace a custom rule, its weight, or other limits.
    let nextGraders = graders;
    if (initialLatency !== latency) {
      if (budget) {
        const params = { ...budget.params };
        if (latency) params.max_latency_ms = Number(latency);
        else delete params.max_latency_ms;
        nextGraders = graders.map(g => g === budget ? { ...g, params } : g);
      } else if (latency) {
        nextGraders = [...graders, { ...defaults[1], params: { max_latency_ms: Number(latency) } }];
      }
    }
    const plan = suite?.evaluation_plan;
    const seeds = plan && items.filter(c => plan.seeds.some(seed => seed.id === c.id));
    if (seeds && !seeds.length) return setError('请至少保留一条种子问题，或通过评测方案调整种子集。');
    setBusy(true);
    setError('');
    try {
      const saved = await saveEvalSuite({
        id: suite?.id, revision: suite?.revision, idempotencyKey: key,
        payload: { application_id: applicationId, name: name.trim(), description: suite?.description ?? '',
          evaluation_plan: plan && seeds ? {...plan, seeds} : undefined, default_graders: nextGraders, cases: items },
      });
      onSaved(saved);
    } catch (cause) {
      setError(errorText(cause));
    } finally {
      setBusy(false);
    }
  }

  return <>
    <main className="evalc-dialog evalc-workpage">
        <header>
          <Button variant="ghost" disabled={busy} onClick={close}><ArrowLeft/>返回</Button>
          <h1>{suite ? '编辑评测集' : '新建评测集'}</h1>
          <span className="evalc-note">{applicationName}</span>
        </header>
        <div className="evalc-dialog__scroll">
          <div className="evalc-fields">
            <label>评测集名称<input id="evalc-name" disabled={busy} value={name} maxLength={120}
              onChange={e => { change(); setName(e.target.value); }}/></label>
            <label>最大延迟（毫秒）<input id="evalc-latency" disabled={busy} inputMode="numeric" value={latency}
              onChange={e => { change(); setLatency(e.target.value); }}/></label>
          </div>
          {graders.length > 0 && <p className="evalc-note">默认评分器　{graders.map(g => g.name).join('、')}</p>}
          <PasteCases disabled={busy} append={rows=>{
            change();
            const keep = cases.length===1 && !suite && !cases[0].item.input && !cases[0].item.expected_text && !cases[0].criteria ? [] : cases;
            setCases([...keep,...rows.map(([input,expected_text,prior],i)=>draftCase({
              ...newCase(i+keep.length+1), name:input.slice(0,64),input,expected_text,
              context_queries:prior?.split('|').map(q=>q.trim()).filter(Boolean),
            }))]);
            page.show(keep.length);
          }}/>
          {cases.slice(page.start,page.end).map((draft, i) => {
            const index = i+page.start;
            const item = draft.item;
            const update = (fields: Partial<EvalCaseItem>) => patch(index, { item: { ...item, ...fields } });
            return <fieldset key={item.id} disabled={busy}>
              <legend>用例 {index + 1}{suite?.evaluation_plan?.seeds.some(c => c.id === item.id) && ' · 种子'}</legend>
              <div className="evalc-fields">
                <label className="evalc-full">用例名称<input value={item.name}
                  onChange={e => update({ name: e.target.value })}/></label>
                <label className="evalc-full">前序问题（可选，每行一轮，同一会话按顺序发送）
                  <textarea rows={2} placeholder="例如，第一轮提供订单号，下一轮补充退货原因" value={(item.context_queries??[]).join('\n')}
                    onChange={e=>update({context_queries:e.target.value.split('\n')})}/></label>
                <label>用户输入<textarea rows={3} value={item.input}
                  onChange={e => update({ input: e.target.value })}/></label>
                <label>参考回复<textarea rows={3} value={item.expected_text}
                  onChange={e => update({ expected_text: e.target.value })}/></label>
                <label className="evalc-full">机评标准（每行一条）<textarea rows={2}
                  placeholder="例如，准确说明订单状态，并给出下一步操作" value={draft.criteria}
                  onChange={e => patch(index, { criteria: e.target.value })}/></label>
              </div>
              <details open={!!(draft.trajectory || draft.required || draft.forbidden)}>
                <summary>工具调用要求</summary>
                <div className="evalc-fields">
                  <label>期望工具轨迹（逗号分隔）<input value={draft.trajectory}
                    onChange={e => patch(index, { trajectory: e.target.value })}/></label>
                  <div className="evalc-field">轨迹匹配模式
                    <Select aria-label="轨迹匹配模式" value={item.trajectory_match_mode} disabled={busy}
                      onValueChange={v => update({ trajectory_match_mode: v as TrajectoryMatchMode })}>
                      <option value="IN_ORDER">按序包含</option><option value="EXACT">严格一致</option>
                      <option value="ANY_ORDER">不限顺序</option>
                    </Select>
                  </div>
                  <label>必须调用（逗号分隔）<input value={draft.required}
                    onChange={e => patch(index, { required: e.target.value })}/></label>
                  <label>禁止调用（逗号分隔）<input value={draft.forbidden}
                    onChange={e => patch(index, { forbidden: e.target.value })}/></label>
                </div>
              </details>
              {!!item.graders?.length && <p className="evalc-note">用例评分器　{item.graders.map(g => g.name).join('、')}</p>}
              {cases.length > 1 && <Button size="sm" variant="ghost"
                onClick={() => { change(); setCases(cases.filter((_, i) => index !== i)); }}>移除用例</Button>}
            </fieldset>;
          })}
          <Button disabled={busy} onClick={() => {
            change(); page.show(cases.length); setCases([...cases, draftCase(newCase(cases.length + 1))]);
          }}><Plus/> 添加用例</Button>
        </div>
        {page.controls}
        {error && <p role="alert">{error}</p>}
        <footer><Button disabled={busy} onClick={close}>取消</Button>
          <Button variant="default" loading={busy} onClick={() => void save()}>保存评测集</Button></footer>
    </main>{guard}
  </>;
}
