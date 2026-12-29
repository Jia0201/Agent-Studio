import { useEffect, useRef, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { Play } from 'lucide-react';
import { Button, Dialog, DialogContent, DialogDescription, DialogTitle, Select } from '@/shared/ui';
import { api, errorText, type Actor } from '@/shared/api/client';
import { chatModelLabel, modelDefaultQuery } from '@/shared/api/modelDefault';
import { workbenchScope, serviceId } from '@/shared/api/workbenchServices';
import { clientUuid } from '@/shared/lib/uuid';
import {
  getEvaluationApproval, getEvaluationJob, startEvalExperiment, startEvaluationJob,
  type EvalRunnerType, type EvalSuiteRecord, type ExperimentRecord, type EvaluationJob, type EvaluationJobInput,
} from '@/features/agents/eval/client';

const uuid = /^[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}$/;
type Version = {id: string; applicationVersionId?: string; applicationId?: string; version: number;
  definition?: {members?: {skills?:{id:string;revision:string|number}[]}[]}};

export async function getVersions(applicationId: string, signal: AbortSignal) {
  const result = await api<{items: Version[]}>('/agent-applications/' + serviceId(applicationId) + '/versions', {signal});
  return result.items.map(v => ({...v, id: v.applicationVersionId ?? v.id}))
    .filter(v => uuid.test(v.id) && (!v.applicationId || v.applicationId === applicationId));
}

const failureReasons: Record<string, string> = {
  EVALUATION_MODEL_UNAVAILABLE: '评测助手模型不可用，请重新选择。',
  EVALUATION_RUNTIME_UNAVAILABLE: '评测助手执行服务暂不可用。',
  EVALUATION_INVALID_ANSWER: '本次回复未满足评测要求，请核对用例与输出。',
  EVALUATION_SENSITIVE_CONTENT: '内容可能包含敏感信息，请脱敏后再评测。',
  EVALUATION_AGENT_FAILED: '评测助手执行失败，请检查模型与评分标准。',
  EVALUATION_TARGET_FAILED: '目标智能体执行失败，本次未生成新报告。请先检查执行服务连接，再核对发布版本、模型和工具。',
  EVALUATION_REPORT_REJECTED: '评测服务未接受本次报告，请核对版本及用例。',
  EVALUATION_INPUT_LIMIT: '评测输入过长，请缩短用例或评分标准。',
  EVALUATION_BUSY: '评测服务繁忙，请稍后再试。',
};

function validResult(job: EvaluationJob, key: string, suite: EvalSuiteRecord) {
  if (job?.request_id !== key) return false;
  if (job.status !== 'completed') return ['running','unknown','failed'].includes(job.status);
  const exp = job.experiment;
  return exp && exp.suite_id === suite.id && exp.suite_version_id === suite.version_id &&
    exp.application_id === suite.application_id && exp.runner === 'studio_platform';
}

export function AgentEvaluationRun({ suite, suites, onPick, applicationName, onComplete, onConfirm }: {
  suite: EvalSuiteRecord;
  suites: EvalSuiteRecord[];
  onPick: (suite:string)=>void;
  applicationName?: string;
  onComplete: (record: ExperimentRecord) => void;
  onConfirm: () => void;
}) {
  const client = useQueryClient();
  const scope = workbenchScope(client);
  const mounted = useRef(false);
  useEffect(() => {
    mounted.current = true;
    return () => { mounted.current = false; };
  }, []);
  function finish(record: ExperimentRecord) {
    if (mounted.current && scope.every((part, i) => part === workbenchScope(client)[i])) onComplete(record);
    else void client.invalidateQueries({queryKey:['studio-eval-experiments',...scope]});
  }
  const [runner, setRunner] = useState<EvalRunnerType>('studio_platform');
  const [candidateId, setCandidateId] = useState('');
  const [baselineId, setBaselineId] = useState('');
  const [judgeId, setJudgeId] = useState('');
  const [contextMode,setContextMode] = useState<'continue'|'single'>('continue');
  const [trials, setTrials] = useState(1);
  const [compare, setCompare] = useState(false);
  const [pending, setPending] = useState<EvaluationJobInput | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const live = runner === 'studio_platform';
  const plan = suite.evaluation_plan;
  const approval = useQuery({
    queryKey: ['studio-eval-approval', ...scope, suite.version_id],
    queryFn: () => getEvaluationApproval(suite.version_id),
    enabled: !!plan && live,
    retry: false,
  });
  const approved = !!plan && approval.isSuccess && approval.data?.approved === true;
  const versions = useQuery({
    queryKey: ['studio-eval-versions', ...scope, suite.application_id],
    queryFn: ({signal}) => getVersions(suite.application_id, signal),
    enabled: live && !!applicationName,
    retry: false,
  });
  const preference = modelDefaultQuery(client.getQueryData<Actor>(['actor']));
  const models = useQuery({ ...preference, enabled: live && preference.enabled !== false });
  const options = versions.data ?? [];
  const candidate = options.find(v => v.id === (candidateId || options[0]?.id));
  const baseline = options.find(v => v.id === baselineId && v.id !== candidate?.id);
  const judges = (models.data?.models ?? []).filter((m: {id: string; runtimes?: string[]}) =>
    uuid.test(m.id) && (!m.runtimes || m.runtimes.includes('agentscope')));
  const judge = judges.find(m => m.id === (judgeId || models.data?.deploymentId || judges[0]?.id));
  const count = suite.cases.length * trials * (baseline ? 2 : 1);
  const previous = suite.cases.reduce((sum,item)=>sum+(item.context_queries?.length ?? 0),0);
  const turns = count + (contextMode==='continue' ? previous * trials * (baseline ? 2 : 1) : 0);
  const jobInput: EvaluationJobInput | null = candidate && judge && approved && count > 0 &&
      !versions.isError && !models.isError && applicationName && (!baselineId || baseline) ? {
    suite_id: suite.id, suite_version_id: suite.version_id, candidate_version_id: candidate.id,
    ...(baseline ? { baseline_version_id: baseline.id } : {}),
    trials, judge_deployment_id: judge.id, confirmed_run_count: count,
    ...(previous ? {context_mode:contextMode,confirmed_turn_count:turns} : {}),
  } : null;

  // Keep the pending request across tab/suite changes in the signed-in QueryClient. Never replay a POST.
  const jobKey = ['studio-eval-job', ...scope, suite.version_id];
  const job = useQuery<EvaluationJob | null>({
    queryKey: jobKey,
    initialData: null,
    gcTime: Infinity,
    queryFn: async () => {
      const current = client.getQueryData<EvaluationJob>(jobKey);
      if (!current || current.status === 'completed' || current.status === 'failed') return current ?? null;
      const result = await getEvaluationJob(current.request_id);
      if (!validResult(result, current.request_id, suite)) return { request_id: current.request_id, status: 'unknown' };
      if (result.status === 'completed' && result.experiment) {
        finish(result.experiment);
        return {status:'completed',request_id:current.request_id};
      }
      return result;
    },
    enabled: query => query.state.data?.status === 'running',
    retry: false,
    refetchOnWindowFocus: false,
    refetchInterval: query => query.state.data?.status === 'running' && !query.state.error ? 2500 : false,
  });
  const current = job.data;
  const unresolved = current?.status === 'running' || current?.status === 'unknown';
  const blocked = busy || unresolved;
  const replayMissing = runner === 'trace_replay' && suite.cases.some(c => !c.source_trace_id);
  const noVersion = !versions.isPending && !options.length;
  const noJudge = !models.isPending && !judges.length;
  async function runLive() {
    if (blocked || !pending || JSON.stringify(pending) !== JSON.stringify(jobInput)) return;
    const key = clientUuid();
    setPending(null);
    setBusy(true);
    setError('');
    client.setQueryData(jobKey, { request_id: key, status: 'unknown' });
    try {
      const result = await startEvaluationJob(pending, key);
      if (!validResult(result, key, suite)) return;
      if (result.status === 'completed' && result.experiment) {
        client.setQueryData(jobKey, {status:'completed',request_id:key});
        finish(result.experiment);
      } else client.setQueryData(jobKey, result);
    } catch (cause) {
      if ((cause as {code?:string})?.code !== 'EVALUATION_RESULT_UNKNOWN') {
        client.setQueryData(jobKey, null);
        setError(errorText(cause));
      }
    } finally {
      setBusy(false);
    }
  }
  async function runOffline() {
    if (blocked || live || replayMissing || !suite.cases.length) return;
    setBusy(true);
    setError('');
    try {
      const simulation = runner === 'local_simulator';
      const candidate = {
        suite_id: suite.id, suite_version_id: suite.version_id, trials,
        candidate_version_id: simulation ? 'simulation-balanced' : 'trace-replay',
        candidate_target: simulation ? { runner, simulated_profile: 'balanced' as const } : { runner },
        emit_to_observability: true,
      };
      const result = await startEvalExperiment(simulation && compare ? {
        ...candidate,
        baseline_version_id: 'simulation-regressed',
        baseline_target: { runner, simulated_profile: 'regressed' },
      } : candidate);
      if (result.suite_id !== suite.id || result.suite_version_id !== suite.version_id) {
        setError('返回的实验版本与当前评测集不匹配，请刷新核对。');
      } else finish(result);
    } catch (cause) {
      setError(errorText(cause));
    } finally {
      setBusy(false);
    }
  }

  return <section className="evalc-config" aria-label="运行配置">
    <div className="evalc-config__fields">
      <div className="evalc-field">评测方式
        <Select aria-label="评测执行器" value={runner} disabled={blocked}
          onValueChange={v => { setRunner(v as EvalRunnerType); setError(''); }}>
          <option value="studio_platform">智能体机评</option>
          <option value="local_simulator">离线模拟</option>
          <option value="trace_replay">Trace 回放</option>
        </Select>
      </div>
      <div className="evalc-field evalc-field--suite">评测集
        <Select aria-label="评测集" value={suite.id} disabled={busy} onValueChange={onPick}>
          {suites.map(item=><option key={item.id} value={item.id}>{item.name} · v{item.revision} · {item.cases.length} 条</option>)}
        </Select>
      </div>
      {live && <>
        <div className="evalc-field">被测版本
          <Select aria-label="候选版本" value={candidate?.id ?? ''} disabled={blocked || !options.length}
            onValueChange={v => { setCandidateId(v); if (v === baselineId) setBaselineId(''); }}>
            <option value="" disabled>{!applicationName ? '无可用智能体' : versions.isPending ? '读取中…' : noVersion ? '暂无发布版本' : '请选择版本'}</option>
            {options.map(v => <option key={v.id} value={v.id}>v{v.version}</option>)}
          </Select>
        </div>
        <div className="evalc-field">基线版本
          <Select aria-label="基线版本" value={baseline?.id ?? ''} disabled={blocked || !options.length}
            onValueChange={setBaselineId}>
            <option value="">不对比基线</option>
            {options.filter(v => v.id !== candidate?.id).map(v => <option key={v.id} value={v.id}>v{v.version}</option>)}
          </Select>
        </div>
        <div className="evalc-field evalc-field--model">评测助手模型
          <Select aria-label="评测助手模型" value={judge?.id ?? ''} disabled={blocked || !judges.length}
            onValueChange={setJudgeId}>
            <option value="" disabled>{models.isPending ? '读取中…' : noJudge ? '暂无可用模型' : '请选择模型'}</option>
            {judges.map(m => <option key={m.id} value={m.id}>{chatModelLabel(m.name,m.model)}</option>)}
          </Select>
        </div>
      </>}
      {runner === 'local_simulator' && <div className="evalc-field">模拟配置
        <Select aria-label="模拟配置" value={String(compare)} disabled={busy} onValueChange={v => setCompare(v === 'true')}>
          <option value="false">均衡模式</option><option value="true">均衡与退化模式对比</option>
        </Select>
      </div>}
      <div className="evalc-field">独立重复次数
        <Select aria-label="重复次数" value={trials} disabled={blocked} onValueChange={v => setTrials(Number(v))}>
          {[1,2,3,4,5].map(k => <option key={k} value={k}>{k} 轮</option>)}
        </Select>
      </div>
      {live && previous>0 && <div className="evalc-field">上下文
        <Select aria-label="上下文" disabled={blocked} value={contextMode} onValueChange={v=>setContextMode(v==='single'?'single':'continue')}>
          <option value="continue">同会话连续提问</option><option value="single">只发最终问题</option>
        </Select>
      </div>}
      <Button variant="default" disabled={blocked || !suite.cases.length || (live ? !jobInput : replayMissing)}
        onClick={() => live ? setPending(jobInput) : void runOffline()}>
        <Play/>{busy ? '提交中…' : live ? '运行评测' : runner === 'trace_replay' ? '回放链路' : '运行模拟'}
      </Button>
    </div>
    {live ? <>
      <div className="evalc-row evalc-approval">
        <span className={'obs-pill ' + (approved ? 'obs-pill--ok' : 'obs-pill--warn')}>
          {approved ? '已确认' : plan && approval.isPending ? '正在核对确认状态' : approval.isError ? '确认状态读取失败' : '待人工确认'}
        </span>
        <span className="evalc-note">{approved ? '机评通过阈值 ' + Math.round(plan!.threshold * 100) + '%' :
          '核对场景、标准、种子集和测试集，确认整套数据后才能运行机评。'}</span>
        {approval.isError && <Button size="sm" disabled={approval.isFetching} onClick={() => void approval.refetch()}>重试读取确认状态</Button>}
        <Button size="sm" disabled={blocked || !applicationName} onClick={onConfirm}>{approved ? '查看评测方案' : '检查并确认'}</Button>
      </div>
      {plan && <dl className="evalc-plan">
        <dt>场景</dt><dd>{plan.scenario}</dd>
        <dt>评分标准</dt><dd>{plan.criteria}</dd>
      </dl>}
      {!applicationName ? <p className="evalc-note">当前智能体不可用，请核对所属空间和访问权限。</p> :
        versions.isError ? <p role="alert">发布版本读取失败。
          <Button size="sm" disabled={versions.isFetching} onClick={() => void versions.refetch()}>重试读取版本</Button></p> :
        noVersion ? <p className="evalc-note">请先发布该智能体的可用版本。</p> :
        !versions.isPending && !candidate ? <p className="evalc-note">请重新选择有效的候选版本。</p> : null}
      {models.isError ? <p role="alert">模型列表读取失败。
        <Button size="sm" disabled={models.isFetching} onClick={() => void models.refetch()}>重试读取模型</Button></p> :
        noJudge ? <p className="evalc-note">请在模型管理中配置可用的聊天模型。</p> :
        !models.isPending && !judge ? <p className="evalc-note">请选择评测助手模型。</p> : null}
      {previous>0 && <p className="evalc-note">每次独立重复使用新会话。本次共发送 {turns} 条消息。</p>}
      {baselineId && !baseline && <p role="alert">所选基线已失效，请重新选择基线版本。</p>}
    </> : <p className="evalc-note">{runner === 'trace_replay' ?
      replayMissing ? '回放要求每条用例都有关联链路，请从 Trace 挖掘评测集。' : '使用已有链路回放，不调用智能体或评测助手。' :
      '使用预设输出模拟运行，仅用于检查规则，不代表智能体的实际表现。'}</p>}
    {!busy && current && current.status !== 'completed' && <div role="status" className="evalc-row">
      <strong>{current.status === 'failed' ? '机评失败' : current.status === 'unknown' || job.isError ?
        '结果未知，请核对状态，勿重复提交。' : '正在执行智能体与机评…'}</strong>
      {current.status === 'failed' && <span>{failureReasons[current.code ?? ''] ?? '请核对执行配置及评测记录。'}</span>}
      {current.total_cases && <><progress value={current.completed_cases ?? 0} max={current.total_cases}/>
        <span>{current.completed_cases ?? 0} / {current.total_cases} 条</span></>}
      <span>请求编号　{current.request_id}</span>
      {unresolved && <Button size="sm" disabled={job.isFetching} onClick={() => void job.refetch()}>核对状态</Button>}
    </div>}
    {error && <p role="alert">{error}</p>}
    <Dialog open={!!pending} onOpenChange={open => !open && setPending(null)}>
      <DialogContent className="evalc-dialog evalc-confirm">
        <DialogTitle>确认运行评测</DialogTitle>
        <DialogDescription>将调用真实模型及目标智能体绑定的工具，可能产生费用或业务操作。</DialogDescription>
        <p>{applicationName} · {suite.name} v{suite.revision}<br/>
          候选 v{candidate?.version}{baseline && ' · 基线 v' + baseline.version} · 评测助手模型 {judge?.name}</p>
        <p>{suite.cases.length} 条用例 × {trials} 轮 × {baseline ? 2 : 1} 个版本</p>
        <strong>智能体执行 {turns} 次，评测助手机评 {count} 次。</strong>
        {JSON.stringify(pending) !== JSON.stringify(jobInput) && <p role="alert">配置已变化，请返回重新确认。</p>}
        <footer><Button onClick={() => setPending(null)}>取消</Button>
          <Button variant="default" disabled={blocked || JSON.stringify(pending) !== JSON.stringify(jobInput)}
            onClick={() => void runLive()}>确认运行</Button></footer>
      </DialogContent>
    </Dialog>
  </section>;
}
