import { useEffect, useMemo, useRef, useState } from 'react';
import { hashKey, useQuery, useQueryClient } from '@tanstack/react-query';
import { ArrowLeft, Check, FileText, Paperclip, Plus, Sparkles, Trash2, X } from 'lucide-react';
import { getEvaluationApproval, saveEvalSuite, type EvalCaseItem, type EvalSuiteRecord } from '@/features/agents/eval/client';
import { accept, addMaterials, checkMaterials } from '@/features/resources/skill-builder/materials';
import { useEditorGuard } from '@/features/studio/useNavigationGuard';
import { errorText, type Actor } from '@/shared/api/client';
import { chatModelLabel, modelDefaultQuery } from '@/shared/api/modelDefault';
import { evalFetch, workbenchScope } from '@/shared/api/workbenchServices';
import { clientUuid } from '@/shared/lib/uuid';
import { Button, Input, Select, Textarea } from '@/shared/ui';
import { inputKey, shortName } from './caseName';
import './seed-workflow.css';
import { useCasePage } from './CaseRows';

type Sample = Pick<EvalCaseItem, 'input' | 'expected_text' | 'rubrics'>;
type Materials = Awaited<ReturnType<typeof addMaterials>>;
type Generation = {
  runId: string;
  model: string;
  documents: number;
  seeds: number;
  added: number;
  duplicate: number;
};
type Props = {
  applicationId: string;
  applicationName: string;
  goal?: string;
  suite?: EvalSuiteRecord;
  onClose: () => void;
  onSaved: (suite: EvalSuiteRecord) => void;
};
const steps = ['场景与资料', '种子集', '扩写测试集', '人工确认'];
const sensitive = /-----BEGIN [A-Z ]*PRIVATE KEY-----|\b(?:sk-|gh[pousr]_)[a-z0-9_-]{16,}|\bbearer\s+[a-z0-9._~+/-]{12,}|(?:api[-_ ]?key|access[-_ ]?token|client[-_ ]?secret|password|密码|密钥)["']?\s*[=:：]\s*["']?[^\s"',}{]{6,}/i;
const unknown = (cause: unknown) => (cause as {code?:string})?.code === 'EVALUATION_RESULT_UNKNOWN';

function newItem(sample: Sample = {input:'', expected_text:'', rubrics:[]}): EvalCaseItem {
  return {
    id: 'case_' + clientUuid(), name: shortName(sample.input),
    input: sample.input, expected_text: sample.expected_text, rubrics: sample.rubrics,
    must_call: [], must_not_call: [], expected_trajectory: [], trajectory_match_mode: 'IN_ORDER', expected_outcome: {},
  };
}
function sampleOf({input, expected_text, rubrics}: Sample): Sample {
  return {input:input.trim(), expected_text:expected_text.trim(), rubrics:rubrics.map(s => s.trim()).filter(Boolean)};
}
function validSample(item: Sample) {
  return item && typeof item.input === 'string' && item.input.trim() && item.input.length <= 4000
    && typeof item.expected_text === 'string' && item.expected_text.length <= 4000
    && Array.isArray(item.rubrics) && item.rubrics.length <= 8
    && item.rubrics.every(r => typeof r === 'string' && r.trim() && r.length <= 500)
    && Boolean(item.expected_text.trim() || item.rubrics.length);
}
function checkCases(items: EvalCaseItem[], kind: string, limit?: number) {
  if (!items.length) return kind+'至少需要一条问题。';
  if (limit && items.length > limit) return kind + '需要 1 至 ' + limit + ' 条问题。';
  const seen = new Set<string>();
  for (const [i, item] of items.entries()) {
    const label = kind + '第 ' + (i + 1) + ' 条';
    if ([item.input, ...(item.context_queries??[]), item.expected_text, ...item.rubrics].some(value=>sensitive.test(value))) {
      return label + '疑似含有凭据，请移除后继续。';
    }
    if (!validSample(sampleOf(item))) return label + '请填写问题和参考答案或评分要点。要点最多 8 条，每条 500 字。';
    const key = JSON.stringify([...(item.context_queries??[]),item.input].map(q=>inputKey(q)));
    if (seen.has(key)) return label + '问题重复，请修改或移除。';
    seen.add(key);
  }
  return '';
}

function reviewedContent(record: Pick<EvalSuiteRecord, 'name'|'cases'|'evaluation_plan'>) {
  return hashKey([
    record.name, record.evaluation_plan,
    record.cases.map(({id, input, context_queries, expected_text, rubrics})=>({id,input,context_queries,expected_text,rubrics})),
  ]);
}

function Documents({items, change, busy, read}: {
  items: Materials; change: (items: Materials) => void; busy: boolean; read: (files: File[]) => void;
}) {
  const file = useRef<HTMLInputElement>(null);
  return <section className="seed-files" aria-label="参考文档">
    <input hidden ref={file} aria-label="选择参考文档" type="file" multiple disabled={busy} accept={accept}
      onChange={e => {read(Array.from(e.target.files ?? [])); e.target.value='';}}/>
    <button type="button" className="seed-drop" disabled={busy || items.length >= 6}
      onClick={() => file.current?.click()} onDragOver={e => e.preventDefault()}
      onDrop={e => {e.preventDefault(); read(Array.from(e.dataTransfer.files));}}>
      <Paperclip/><span><strong>上传 PRD、接口文档或示例</strong>，也可拖放到这里</span>
      <small>支持 PDF、DOCX、MD、JSON、YAML 等。最多 6 份，单份 10 MiB、16,000 字，合计 24,000 字。</small>
    </button>
    {items.map((item, i) => <div key={item.name} className="seed-document">
      <details><summary><FileText/>{item.name} · {item.content.length} 字 · 校对文字</summary>
        <Textarea aria-label={'文档文字 ' + item.name} value={item.content} disabled={busy} rows={6} maxLength={16000}
          onChange={e => change(items.map((m,j) => j===i ? {...m,content:e.target.value} : m))}/>
      </details>
      <Button variant="ghost" size="icon" aria-label={'移除 ' + item.name} disabled={busy}
        onClick={() => change(items.filter((_,j) => j!==i))}><X/></Button>
    </div>)}
    <small>在浏览器中提取文字。生成和扩写时会将文档文字发送给所选模型，请先校对并移除敏感内容。</small>
  </section>;
}

function Question({item,label,change,remove}: {
  item: EvalCaseItem; label: string; change: (value: Partial<Sample>) => void; remove: () => void;
}) {
  return <fieldset className="seed-case">
    <legend>{label}</legend>
    <Button className="seed-remove" variant="ghost" size="icon" aria-label={'移除' + label} onClick={remove}><Trash2/></Button>
    <label>问题<Textarea aria-label={label+' 问题'} rows={2} maxLength={4000} value={item.input}
      onChange={e=>change({input:e.target.value})}/></label>
    <label>参考答案<Textarea aria-label={label+' 参考答案'} rows={2} maxLength={4000} value={item.expected_text}
      onChange={e=>change({expected_text:e.target.value})}/></label>
    <label>评分要点<Textarea aria-label={label+' 评分要点'} rows={2} placeholder="每行一条，最多 8 条"
      value={item.rubrics.join('\n')} onChange={e=>change({rubrics:e.target.value.split('\n')})}/></label>
  </fieldset>;
}

export function SeedWorkflow({applicationId, applicationName, goal, suite, onSaved, onClose}: Props) {
  const client = useQueryClient();
  const catalog = useQuery(modelDefaultQuery(client.getQueryData<Actor>(['actor'])));
  const models = (catalog.data?.models ?? []).filter((m: {runtimes?: string[]; id: string}) =>
    !m.runtimes || m.runtimes.includes('agentscope'));
  const [choice, setChoice] = useState('');
  const selected = choice || catalog.data?.deploymentId;
  const deployment = models.find(m => m.id === selected)?.id ?? (!choice && models.length===1 ? models[0].id : '');
  const plan = suite?.evaluation_plan;
  const [name, setName] = useState(suite?.name ?? (applicationName + '评测集').slice(0,120));
  const [scenario, setScenario] = useState(plan?.scenario ?? goal ?? '');
  const [criteria, setCriteria] = useState(plan?.criteria ?? '');
  const [threshold, setThreshold] = useState(String(plan?.threshold ?? 0.7));
  const [materials, setMaterials] = useState<Materials>([]);
  // The editor may have changed or removed a case after it was marked as a seed.
  // Use the current cases as the authoritative source, including their tool assertions.
  const [seeds, setSeeds] = useState(() => (suite?.cases ?? []).filter(c =>
    plan?.seeds.some(s => s.id ? s.id === c.id : s.input === c.input)));
  const [others, setOthers] = useState(() => (suite?.cases ?? []).filter(c => !seeds.includes(c)));
  const [count, setCount] = useState('3');
  const [expandCount, setExpandCount] = useState('5');
  const [step, setStep] = useState(0);
  const [busy, setBusy] = useState('');
  const [error, setError] = useState('');
  const [notice, setNotice] = useState('');
  const [generations, setGenerations] = useState<Generation[]>([]);
  const [dirty, setDirty] = useState(false);
  const [saved, setSaved] = useState<EvalSuiteRecord>();
  const {guard, requestLeave} = useEditorGuard(!saved && (dirty || !!busy));
  const scroll = useRef<HTMLDivElement>(null);
  const [scope] = useState(() => workbenchScope(client));
  const [conversationId] = useState(clientUuid);
  const stillHere = () => scroll.current && hashKey(scope) === hashKey(workbenchScope(client));
  const requests = useRef<Record<string,{body:string,key:string}>>({});
  const cases = [...seeds, ...others];
  const original = useMemo(()=>new Map(suite?.cases.map(item=>[item.id,item])),[suite]);
  const existing = (id: string) => original.get(id);
  useEffect(() => { if (scroll.current) scroll.current.scrollTop = 0; }, [step]);

  const choices = useCasePage(others.length, '选取种子');
  const page = useCasePage(step===3 ? cases.length : step===2 ? others.length : seeds.length, '确认用例');
  function change() {setDirty(true); setError(''); setNotice('');}
  function go(next: number) {setError(''); setNotice(''); page.show(0);setStep(next);}
  function close() {
    if (busy) return;
    if (saved) void client.invalidateQueries({queryKey:['studio-eval-suites', ...workbenchScope(client)]});
    requestLeave(onClose);
  }

  // Retain request identity across unknown outcomes, including a failed approval after a successful save.
  function keyFor(action: string, body: string) {
    if (requests.current[action]?.body !== body) requests.current[action]={body,key:clientUuid()};
    return requests.current[action].key;
  }

  async function read(files: File[]) {
    if (busy || !files.length) return;
    if (files.some(file=>sensitive.test(file.name))) return setError('文件名疑似含有凭据，请重命名后再添加。');
    setBusy('正在提取文档文字…');setError('');
    try {setMaterials(await addMaterials(materials,files));change();}
    catch (e) {setError(errorText(e));}
    finally {setBusy('');}
  }

  function validateSetup() {
    if (!stillHere()) return '当前身份或工作空间已变化，请重新打开评测集。';
    if (!applicationId || (suite && suite.application_id !== applicationId)) return '请先选择评测集所属的智能体。';
    if (!name.trim() || name.trim().length>120) return '请填写 1 到 120 字的评测集名称。';
    if (!scenario.trim() || !criteria.trim()) return '请填写业务场景和评分标准。';
    if ([name, scenario, criteria].some(value => sensitive.test(value))) return '评测信息疑似含有凭据，请移除后继续。';
    if (threshold.trim()==='' || !Number.isFinite(+threshold) || +threshold<0 || +threshold>1) return '通过阈值应在 0 到 1 之间。';
    return '';
  }

  function next() {
    const issue = step===0 ? validateSetup() : step===1 ? checkCases(seeds,'种子集',20) : checkCases(cases,'测试集');
    if (issue) return setError(issue);
    if (step===2 && !suite && !others.length)
      return setError('请至少添加一条独立的测试用例，或返回上一步让助手扩写。');
    go(step+1);
  }

  async function generate(stage: 'seed'|'expand') {
    if (busy || !deployment || catalog.isError) return;
    const expanding = stage==='expand';
    const issue = validateSetup() || (expanding && checkCases(seeds,'种子集',20));
    if (issue) return setError(issue);
    const amount = Number(expanding ? expandCount : count);
    const limit = expanding ? 20 : 20-seeds.length;
    if (!Number.isInteger(amount) || amount<1 || amount>limit) return setError(limit>0
      ? '本次可生成 1 至 '+limit+' 条问题。' : '已达到用例上限，请先移除部分问题。');
    const samples = expanding ? seeds.map(sampleOf) : [];
    if (materials.some(m => sensitive.test(m.name) || sensitive.test(m.content))) {
      return setError('参考文档疑似含有凭据，请校对文字并移除敏感内容。');
    }
    const total = materials.reduce((n,m)=>n+m.content.length,0) +
      samples.reduce((n,s)=>n+s.input.length+s.expected_text.length+s.rubrics.join('').length,0);
    if (total>48000) return setError('文档和种子合计最多 48,000 字，请精简后再扩写。');
    const body = JSON.stringify({stage,conversation_id:conversationId,deployment_id:deployment,scenario:scenario.trim(),criteria:criteria.trim(),
      count:amount,materials,...(expanding && {confirmed_seeds:true,seeds:samples})});
    setBusy(expanding ? '正在扩写测试集…' : '正在生成种子问题…');
    setError('');setNotice('');
    try {
      checkMaterials(materials);
      const result = await evalFetch<{items: Sample[]; run_id:string}>('/v1/generations',{method:'POST',key:keyFor(stage,body),body});
      delete requests.current[stage];
      if (!stillHere()) return;
      if (!Array.isArray(result?.items) || result.items.length!==amount || !result.items.every(validSample)
          || typeof result.run_id!=='string' || !result.run_id.trim()) {
        return setError('生成结果不完整或格式不正确，请核对模型和输入。');
      }
      const seen = new Set(cases.map(c=>inputKey(c.input)));
      const fresh: EvalCaseItem[] = [];
      for (const item of result.items) {
        const key = inputKey(item.input);
        if (seen.has(key)) continue;
        seen.add(key);
        fresh.push({...newItem(sampleOf(item)), tags:[expanding ? 'generated-expansion' : 'generated-seed', 'generation:' + result.run_id]});
      }
      if (expanding) setOthers([...others,...fresh]); else setSeeds([...seeds,...fresh]);
      change();go(expanding ? 2 : 1);
      const duplicate = result.items.length - fresh.length;
      const model = models.find(item => item.id === deployment);
      setGenerations(previous => [...previous, {
        runId:result.run_id, model:model ? chatModelLabel(model.name, model.model) : deployment,
        documents:materials.length, seeds:samples.length, added:fresh.length, duplicate,
      }]);
      setNotice('新增 '+fresh.length+' 条'+(expanding ? '测试用例' : '种子问题') + (duplicate ? '，跳过 '+duplicate+' 条重复问题。' : '。'));
    } catch (e) {
      if (!unknown(e)) delete requests.current[stage];
      setError(unknown(e) ? '生成结果未知。保留原输入再次点击，可用同一请求号核对结果。' : errorText(e));
    }
    finally {setBusy('');}
  }

  async function confirm() {
    if (busy) return;
    const issue = validateSetup() || checkCases(seeds,'种子集',20) || checkCases(cases,'测试集');
    if (issue) return setError(issue);
    const clean = cases.map(c=>({...c,...sampleOf(c),name:existing(c.id)?.name.trim() || shortName(c.input)}));
    const order = new Map(suite?.cases.map((c,i)=>[c.id,i]));
    const payload = {
      application_id:applicationId,name:name.trim(),description:suite?.description ?? '',
      default_graders:suite?.default_graders ?? [{type:'safety_guardrail',name:'安全检查',threshold:1}],
      cases:[...clean].sort((a,b)=>(order.get(a.id) ?? Infinity)-(order.get(b.id) ?? Infinity)),
      evaluation_plan:{scenario:scenario.trim(),criteria:criteria.trim(),threshold:Number(threshold),seeds:clean.slice(0,seeds.length)},
    };
    const unchanged = suite && hashKey([payload])===hashKey([{
      application_id:suite.application_id,name:suite.name,description:suite.description,default_graders:suite.default_graders,
      cases:suite.cases,evaluation_plan:suite.evaluation_plan,
    }]);
    setError(''); setBusy('正在保存并确认…');
    try {
      const record = saved ?? (unchanged ? suite : await saveEvalSuite({
        id:suite?.id,revision:suite?.revision,payload,idempotencyKey:keyFor('save',JSON.stringify(payload)),
      }));
      if (!stillHere()) return;
      if (!record?.id || !record.version_id || record.application_id!==applicationId || (suite && record.id!==suite.id)
          || !Array.isArray(record.cases) || reviewedContent(record)!==reviewedContent(payload)) {
        return setError('保存回执无法核对，未提交确认。请先刷新评测集。');
      }
      setSaved(record);
      const body = JSON.stringify({suite_id:record.id,suite_version_id:record.version_id});
      if (saved) {
        const status = await getEvaluationApproval(record.version_id);
        if (!stillHere()) return;
        if (status.approved === true) return onSaved(record);
      }
      const receipt = await evalFetch<{approved:boolean}>('/v1/approvals',{method:'POST',body,key:keyFor('approve',body)});
      if (receipt?.approved !== true) return setError('尚未收到该版本的确认回执，请核对后再运行。');
      if (stillHere()) onSaved(record);
    } catch (e) {setError(errorText(e));}
    finally {setBusy('');}
  }

  const editingSeeds = step===1;
  const editing = editingSeeds ? seeds : others;
  const update = editingSeeds ? setSeeds : setOthers;
  const label = editingSeeds ? '种子' : '用例';
  const manual = step===0 ? seeds.length ? '查看种子集' : others.length ? '选择已有用例' : '手动录入'
    : step===1 ? '查看测试集' : '人工确认';

  return <>
    <main className="seed-workflow evalc-workpage">
      <header>
        <Button variant="ghost" aria-label="关闭评测集" disabled={!!busy} onClick={close}><ArrowLeft/>返回</Button>
        <h1>{suite ? '确认评测集' : '生成评测集'}</h1>
        <span className="evalc-note">{applicationName}</span>
      </header>
      <ol className="seed-progress" aria-label="评测集流程">
        {steps.map((title,i)=><li key={title} aria-current={step===i ? 'step' : undefined} className={step>i ? 'done' : ''}>
          <span>{step>i ? <Check/> : i+1}</span>{title}
        </li>)}
      </ol>
      <div className="seed-scroll" ref={scroll} aria-busy={!!busy}>
        <fieldset className="seed-fields" disabled={!!busy}>
          {step===0 && <>
            <div className="seed-pair">
              <label>评测集名称<Input aria-label="评测集名称" maxLength={120} value={name}
                onChange={e=>{change();setName(e.target.value);}}/></label>
              <label>通过阈值（0 – 1）<Input aria-label="通过阈值" type="number" min={0} max={1} step={0.05}
                value={threshold} onChange={e=>{change();setThreshold(e.target.value);}}/></label>
            </div>
            <label>业务场景<Textarea aria-label="业务场景" rows={3} maxLength={4000} value={scenario}
              placeholder="例如，客服助手根据订单号查询售后进度，需覆盖找不到订单和越权查询。"
              onChange={e=>{change();setScenario(e.target.value);}}/></label>
            <label>评分标准<Textarea aria-label="评分标准" rows={3} maxLength={4000} value={criteria}
              placeholder="例如，准确说明订单状态，不展示其他用户的信息。查不到时说明原因并引导补充订单号。"
              onChange={e=>{change();setCriteria(e.target.value);}}/></label>
            <Documents items={materials} change={items=>{change();setMaterials(items);}} busy={!!busy} read={read}/>
          </>}
          {step<2 && <>
            <div className="seed-pair">
              <div className="seed-model">种子问题生成助手
                <Select aria-label="生成模型" value={deployment} disabled={!!busy || !models.length || catalog.isError}
                  onValueChange={setChoice}>
                  <option value="" disabled>选择生成模型</option>
                  {models.map(m=><option key={m.id} value={m.id}>{chatModelLabel(m.name,m.model)}</option>)}
                </Select>
              </div>
              <label>{step===0 ? '种子数量' : '扩写数量'}（1 – 20）
                <Input aria-label={step===0 ? '种子数量' : '扩写数量'} type="number" min={1} max={20}
                  value={step===0 ? count : expandCount}
                  onChange={e=>{setError('');(step===0 ? setCount : setExpandCount)(e.target.value);}}/>
              </label>
            </div>
            {catalog.isPending ? <p role="status">正在读取生成模型…</p> :
              (catalog.isError || !models.length) && <p>{catalog.isError ? '模型读取失败。' : '当前空间没有可用的生成模型。'}
                可手动录入问题。{catalog.isError && <Button size="sm" disabled={catalog.isFetching} onClick={() => void catalog.refetch()}>重试读取模型</Button>}</p>}
          </>}
          {editingSeeds && others.length>0 && <details className="seed-pick" open={!seeds.length}>
            <summary>从测试集选取种子（{others.length}）</summary>
            {others.slice(choices.start,choices.end).map((c,i)=><div key={c.id}><span>{c.input || c.name}</span>
              <Button size="sm" disabled={seeds.length>=20} aria-label={'选为种子 '+(choices.start+i+1)}
                onClick={()=>{change();setSeeds([...seeds,c]);setOthers(others.filter(item=>item!==c));}}>选为种子</Button>
            </div>)}{choices.controls}
          </details>}
          {notice && <p className="seed-notice" role="status">{notice}</p>}
          {generations.length > 0 && <details className="seed-pick" aria-label="生成助手执行记录">
            <summary>生成助手执行记录 · {generations.length}</summary>
            {generations.map(record => <div key={record.runId}>
              <div>
                <strong>{record.seeds ? '扩写测试集' : '生成种子问题'}</strong> · {record.model}
                <p>参考文档 {record.documents} 份{record.seeds > 0 && <> · 已确认种子 {record.seeds} 条</>}
                  {' · '}新增 {record.added} 条{record.duplicate > 0 && <> · 跳过重复 {record.duplicate} 条</>}</p>
                <small>运行编号　{record.runId}</small>
              </div>
            </div>)}
          </details>}
          {(step===1 || step===2) && <>
            <div className="seed-row">
              <h3>{editingSeeds ? '种子问题 · '+seeds.length : '测试集 · '+cases.length+' 条（含种子 '+seeds.length+' 条）'}</h3>
              <Button size="sm" disabled={editingSeeds && seeds.length>=20}
                onClick={()=>{change();page.show(editing.length);update([...editing,newItem()]);}}><Plus/>添加{label}</Button>
            </div>
            <p>{editingSeeds ? '核对种子问题和期望，再用当前种子扩写边界、异常等场景。' :
              '已保留种子问题。可调整扩写和已有用例，或返回上一步继续扩写。'} 每条问题至少填写参考答案或评分要点。</p>
            {step===2 && <details className="seed-pick"><summary>查看种子问题（{seeds.length}）</summary>
              {seeds.map(c=><p key={c.id}>{c.input}</p>)}</details>}
            {editing.slice(page.start,page.end).map((item,i)=><Question key={item.id} item={item} label={label+' '+(page.start+i+1)}
              change={patch=>{change(); update(editing.map(c=>c===item ? {...c,...patch} : c));}}
              remove={()=>{
                change();update(editing.filter(c=>c!==item));
                if (editingSeeds && existing(item.id)) setOthers([...others,item]);
              }}/>)}
          </>}
          {step===3 && <>
            <h3>{name} · {cases.length} 条问题</h3>
            <dl className="seed-review">
              <dt>业务场景</dt><dd>{scenario}</dd>
              <dt>评分标准</dt><dd>{criteria}</dd>
              <dt>通过阈值</dt><dd>{threshold}</dd>
            </dl>
            <p>请核对 {seeds.length} 条种子问题和 {others.length} 条其他测试用例。确认后，你就可以用这个版本发起机评。</p>
            {cases.slice(page.start,page.end).map((item,i)=><section className="seed-check" key={item.id}>
              <h4><span>{page.start+i<seeds.length ? '种子 '+(page.start+i+1) : '用例 '+(page.start+i-seeds.length+1)}</span>{item.input}</h4>
              {item.context_queries?.map((q,n)=><p key={n}>前序 {n+1} · {q}</p>)}
              {item.expected_text.trim() && <p>参考答案 · {item.expected_text}</p>}
              {item.rubrics.filter(s=>s.trim()).map((r,j)=><p key={j}>评分要点 · {r}</p>)}
            </section>)}
          </>}
        </fieldset>
      </div>
      <footer>
        {step>0 && page.controls}
        {error && <p role="alert">{saved ? '已保存评测集，尚未确认生效。' : ''}{error}</p>}
        {busy && <p role="status">{busy}</p>}
        <div className="seed-actions">
          {step>0 && !saved && <Button onClick={()=>go(step-1)} disabled={!!busy} variant="ghost">上一步</Button>}
          {step<3 && <Button disabled={!!busy} variant={step<2 ? 'outline' : 'default'} onClick={next}>{manual}</Button>}
          {step<2 ? <Button variant="default" disabled={!deployment || !!busy || catalog.isError || (step===1 && !seeds.length)}
            onClick={()=>void generate(step===0 ? 'seed' : 'expand')}><Sparkles/>{step===0 ? '生成种子问题' : '扩写测试集'}</Button> :
            step===3 && <Button variant="default" disabled={!!busy} onClick={()=>void confirm()}><Check/>确认并生效</Button>}
        </div>
      </footer>
    </main>
    {guard}
  </>;
}
