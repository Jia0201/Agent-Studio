import { evalFetch, serviceId } from '@/shared/api/workbenchServices';

export type TrajectoryMatchMode = 'EXACT' | 'IN_ORDER' | 'ANY_ORDER';
export type EvalRunnerType = 'local_simulator' | 'studio_platform' | 'trace_replay';

export interface ToolCallExpectation {
  name: string;
  args_subset?: Record<string, unknown> | null;
}

export interface GraderSpec {
  name: string;
  type: string;
  threshold: number;
  weight?: number;
  params?: Record<string, unknown>;
}

export interface EvalCaseItem {
  context_queries?: string[];
  id: string;
  name: string;
  input: string;
  expected_text: string;
  must_call: string[];
  must_not_call: string[];
  expected_trajectory: ToolCallExpectation[];
  trajectory_match_mode: TrajectoryMatchMode;
  expected_outcome: Record<string, unknown>;
  rubrics: string[];
  graders?: GraderSpec[];
  tags?: string[];
  source_trace_id?: string | null;
}

export interface EvaluationPlan {
  scenario: string;
  criteria: string;
  threshold: number;
  seeds: EvalCaseItem[];
}

export interface EvalSuiteRecord {
  evaluation_plan?: EvaluationPlan;
  id: string;
  version_id: string;
  revision: number;
  application_id: string;
  name: string;
  description: string;
  default_graders: GraderSpec[];
  cases: EvalCaseItem[];
  created_at: string;
  updated_at: string;
}

export interface GraderResultItem {
  grader_name: string;
  grader_type: string;
  tier: 'code' | 'model' | 'human';
  score: number;
  threshold: number;
  passed: boolean;
  label: string;
  explanation: string;
  judge_mode: string;
  meaningful?: boolean;
  needs_review?: boolean;
}

export interface TrialResultItem {
  judge_run_id?: string;
  trial_index: number;
  version_label: string;
  application_version_id: string;
  case_id: string;
  case_name: string;
  passed: boolean;
  overall_score: number;
  failures: string[];
  grader_results: GraderResultItem[];
  transcript: {
    context_turns?: {input:string;output_text:string;run_id:string}[];
    run_id?: string | null;
    session_id?: string | null;
    trace_id?: string | null;
    output_text: string;
    tool_calls: Array<{ name: string; arguments: Record<string, unknown>; status: string }>;
    outcome: Record<string, unknown>;
    latency_ms: number;
    total_tokens?: number;
    cost_usd?: number;
    status: string;
  };
}

export interface CaseSummaryStat {
  case_id: string;
  case_name: string;
  application_version_id: string;
  version_label: string;
  trials: number;
  passed_trials: number;
  pass_rate: number;
  pass_at_k: Record<string, number>;
  pass_power_k: Record<string, number>;
  avg_score: number;
  avg_latency_ms: number;
  avg_tokens: number;
  total_cost_usd: number;
  status: 'passed' | 'failed' | 'flaky';
  failures: string[];
  latest_run_id?: string | null;
  latest_session_id?: string | null;
  latest_trace_id?: string | null;
}

export interface ExperimentRecord {
  parts?: {id:string;offset:number;count:number;passed:number}[];
  runner?: EvalRunnerType;
  judge_deployment_id?: string;
  id: string;
  name: string;
  application_id: string;
  suite_id: string;
  suite_version_id: string;
  suite_name: string;
  candidate_version_id: string;
  baseline_version_id?: string | null;
  trials: number;
  status: 'running' | 'completed' | 'failed';
  created_at: string;
  completed_at?: string | null;
  summary: {
    total_cases: number;
    total_trials: number;
    candidate_passed_cases: number;
    candidate_flaky_cases: number;
    candidate_failed_cases: number;
    candidate_pass_rate: number;
    candidate_pass_at_k: number;
    candidate_pass_power_k: number;
    candidate_avg_score: number;
    total_cost_usd: number;
    avg_latency_ms: number;
    graders?: Record<string, { grader_type: string; tier: string; pass_rate: number; avg_score: number }>;
  };
  case_stats: CaseSummaryStat[];
  trial_results: TrialResultItem[];
  comparison?: {
    candidate_avg_score: number;
    baseline_avg_score: number;
    score_delta: number;
    candidate_pass_rate: number;
    baseline_pass_rate: number;
    pass_rate_delta: number;
    improved: number;
    regressed: number;
    unchanged: number;
    release_gate: 'pass' | 'review_required';
  } | null;
}

export interface HumanReviewSummary {
  items: Array<{
    id: string;
    case_id: string;
    trial_index: number;
    reviewer: string;
    passed: boolean;
    score: number;
    comment: string;
    agrees_with_model: boolean | null;
    created_at: string;
  }>;
  calibration: {
    count: number;
    exact_agreement: number | null;
    cohens_kappa: number | null;
  };
}

export function evalSuiteExportUrl(id: string) {
  return `/api/eval/v1/suites/${serviceId(id)}/export?format=promptfoo_yaml`;
}

export function listEvalSuites(applicationId?: string) {
  const qs = applicationId
    ? `?application_id=${encodeURIComponent(applicationId)}`
    : '';
  return evalFetch<{ items: EvalSuiteRecord[] }>(`/v1/suites${qs}`);
}

export function saveEvalSuite(params: {
  id?: string;
  revision?: number;
  idempotencyKey: string;
  payload: {
    application_id: string;
    name: string;
    description: string;
    evaluation_plan?: EvaluationPlan;
    default_graders: GraderSpec[];
    cases: EvalCaseItem[];
  };
}) {
  return evalFetch<EvalSuiteRecord>(params.id ? `/v1/suites/${serviceId(params.id)}` : '/v1/suites', {
    method: params.id ? 'PATCH' : 'POST',
    key: params.idempotencyKey,
    revision: params.id ? params.revision : undefined,
    body: JSON.stringify(params.payload),
  });
}

export function importEvalSuite(params: {
  application_id: string;
  format: 'promptfoo_yaml' | 'adk_evalset' | 'studio_json';
  content: string;
  suite_name?: string;
}) {
  return evalFetch<EvalSuiteRecord>('/v1/suites/import', {
    method: 'POST',
    body: JSON.stringify(params),
  });
}

export function mineEvalSuiteFromTraces(params: {
  application_id: string;
  suite_name: string;
  trace_ids: string[];
},key?:string) {
  return evalFetch<EvalSuiteRecord>('/v1/datasets/from-traces', {
    key,
    method: 'POST',
    body: JSON.stringify({
      ...params,
      include_trajectory: true,
      include_safety_grader: true,
    }),
  });
}

export function listEvalExperiments(applicationId?: string) {
  const qs = applicationId
    ? `?application_id=${encodeURIComponent(applicationId)}`
    : '';
  return evalFetch<{ items: ExperimentRecord[] }>(`/v1/experiments${qs}`);
}

type OfflineTarget =
  | { runner: 'trace_replay'; simulated_profile?: never }
  | { runner: 'local_simulator'; simulated_profile?: 'balanced' | 'strict' | 'regressed' | 'unsafe' };

type OfflineExperiment =
  ({ suite_id: string; suite_version_id?: string } | { suite_id?: string; suite_version_id: string }) &
  ({ baseline_version_id: string; baseline_target?: OfflineTarget } |
    { baseline_version_id?: never; baseline_target?: never }) & {
  name?: string;
  candidate_version_id?: string;
  trials?: number;
  candidate_target?: OfflineTarget;
  emit_to_observability?: boolean;
};

export function startEvalExperiment(payload: OfflineExperiment) {
  return evalFetch<ExperimentRecord>('/v1/experiments', {
    method: 'POST',
    body: JSON.stringify(payload),
  });
}

export function listHumanReviews(experimentId: string) {
  return evalFetch<HumanReviewSummary>(
    `/v1/reviews?experiment_id=${encodeURIComponent(experimentId)}`
  );
}

export function submitHumanReview(payload: {
  experiment_id: string;
  case_id: string;
  trial_index: number;
  reviewer?: string;
  passed: boolean;
  score: number;
  comment: string;
}) {
  return evalFetch('/v1/reviews', {
    method: 'POST',
    body: JSON.stringify(payload),
  });
}

// --- Graders Catalog & Benchmark Templates ---
export interface GraderCatalogItem {
  type: string;
  tier: 'code' | 'model' | 'skill';
  source: string;
  name: string;
}

export interface BenchmarkTemplateSummary {
  id: string;
  kind: 'agent' | 'skill';
  name: string;
  source: string;
  description: string;
  tags: string[];
}

export function listEvalGraders() {
  return evalFetch<{ items: GraderCatalogItem[] }>('/v1/graders');
}

export function listEvalTemplates() {
  return evalFetch<{ items: BenchmarkTemplateSummary[] }>('/v1/templates');
}

export function instantiateEvalTemplate(templateId: string, applicationId?: string) {
  const qs = applicationId ? `?application_id=${encodeURIComponent(applicationId)}` : '';
  return evalFetch<{ kind: 'agent' | 'skill'; suite: EvalSuiteRecord | SkillEvalSuiteRecord }>(
    `/v1/templates/${serviceId(templateId)}/instantiate${qs}`,
    { method: 'POST', body: '{}' }
  );
}

// --- Skills Evaluation Types & API ---
export interface SkillFileItem {
  path: string;
  content: string;
}

export interface SkillDefinitionPayload {
  published_version?:string;
  content_digest?:string;
  skill_id?: string | null;
  name: string;
  description: string;
  skill_markdown: string;
  files: SkillFileItem[];
}

export interface SkillTriggerQueryItem {
  id: string;
  query: string;
  should_trigger: boolean;
  note?: string;
}

export interface SkillBenchmarkCaseItem {
  id: string;
  name: string;
  prompt: string;
  expected_assertions: string[];
  forbidden_patterns: string[];
  expected_files: string[];
  rubrics: string[];
}

export interface SkillEvalSuiteRecord {
  id: string;
  revision: number;
  name: string;
  description: string;
  skill: SkillDefinitionPayload;
  trigger_queries: SkillTriggerQueryItem[];
  benchmark_cases: SkillBenchmarkCaseItem[];
  created_at: string;
  updated_at: string;
}

export interface SkillAuditCheck {
  id: string;
  title: string;
  status: 'pass' | 'warning' | 'fail';
  score: number;
  detail: string;
  suggestion?: string | null;
}

export interface SkillAuditReport {
  skill_name: string;
  overall_score: number;
  grade: 'A' | 'B' | 'C' | 'D';
  passed: boolean;
  frontmatter_detected: boolean;
  line_count: number;
  estimated_tokens: number;
  checks: SkillAuditCheck[];
}

export interface SkillTriggerReport {
  eval_mode: 'llm' | 'semantic_offline';
  total: number;
  tp: number;
  fp: number;
  fn: number;
  tn: number;
  precision: number;
  recall: number;
  f1: number;
  false_positive_rate: number;
  passed: boolean;
  suggestions: string[];
  items: Array<{
    query_id: string;
    query: string;
    should_trigger: boolean;
    predicted_trigger: boolean;
    confidence: number;
    outcome: 'TP' | 'FP' | 'FN' | 'TN';
    matched_terms: string[];
    rationale: string;
  }>;
}

export interface SkillBenchmarkReport {
  trials: number;
  with_skill_pass_rate: number;
  without_skill_pass_rate: number;
  pass_rate_delta: number;
  with_skill_avg_score: number;
  without_skill_avg_score: number;
  score_delta: number;
  avg_token_overhead: number;
  avg_latency_overhead_ms: number;
  verdict: 'significant_uplift' | 'neutral' | 'regression';
  cases: Array<{
    case_id: string;
    case_name: string;
    with_skill_pass_rate: number;
    without_skill_pass_rate: number;
    pass_rate_delta: number;
    with_skill_score: number;
    without_skill_score: number;
    score_delta: number;
    pass_at_k: Record<string, number>;
    pass_power_k: Record<string, number>;
    with_skill_tokens: number;
    without_skill_tokens: number;
    token_overhead: number;
    with_skill_latency_ms: number;
    without_skill_latency_ms: number;
    with_skill_output: string;
    without_skill_output: string;
    assertion_details: Array<{ kind: string; target: string; passed: boolean }>;
    verdict: 'improved' | 'regressed' | 'unchanged';
  }>;
}

export interface SkillEvalRunRecord {
  suite_revision?:number;
  id: string;
  suite_id?: string | null;
  skill_name: string;
  skill_id?: string | null;
  created_at: string;
  audit?: SkillAuditReport | null;
  triggers?: SkillTriggerReport | null;
  benchmark?: SkillBenchmarkReport | null;
  overall_score: number;
  release_gate: 'pass' | 'review_required';
  trace_id: string;
}

export function auditSkillEval(skill: SkillDefinitionPayload) {
  return evalFetch<SkillAuditReport>('/v1/skills/audit', {
    method: 'POST',
    body: JSON.stringify(skill),
  });
}

export function listSkillEvalSuites() {
  return evalFetch<{ items: SkillEvalSuiteRecord[] }>('/v1/skills/suites');
}

export function saveSkillEvalSuite(
  payload: Omit<SkillEvalSuiteRecord, 'id' | 'revision' | 'created_at' | 'updated_at'>,
  id?: string
) {
  return evalFetch<SkillEvalSuiteRecord>(id ? `/v1/skills/suites/${serviceId(id)}` : '/v1/skills/suites', {
    method: id ? 'PUT' : 'POST',
    body: JSON.stringify(payload),
  });
}

export function runSkillEval(payload: {
  revision?:number;
  suite_id?: string;
  skill?: SkillDefinitionPayload;
  trigger_queries?: SkillTriggerQueryItem[];
  benchmark_cases?: SkillBenchmarkCaseItem[];
  trials?: number;
  run_audit?: boolean;
  run_triggers?: boolean;
  run_benchmark?: boolean;
  emit_to_observability?: boolean;
}) {
  return evalFetch<SkillEvalRunRecord>('/v1/skills/runs', {
    method: 'POST',
    body: JSON.stringify(payload),
  });
}

export function listSkillEvalRuns(suiteId?: string) {
  const qs = suiteId ? `?suite_id=${encodeURIComponent(suiteId)}` : '';
  return evalFetch<{ items: SkillEvalRunRecord[] }>(`/v1/skills/runs${qs}`);
}

export interface EvaluationJobInput {
  suite_id: string;
  suite_version_id: string;
  candidate_version_id: string;
  baseline_version_id?: string;
  trials: number;
  judge_deployment_id: string;
  confirmed_run_count: number;
  context_mode?: 'single'|'continue';
  confirmed_turn_count?: number;
}

export interface EvaluationJob {
  completed_cases?:number;
  total_cases?:number;
  request_id: string;
  status: 'running' | 'completed' | 'failed' | 'unknown';
  experiment?: ExperimentRecord;
  code?: string;
}

export function getEvaluationApproval(version: string) {
  return evalFetch<{ approved: boolean }>('/v1/approvals/' + serviceId(version));
}

export function startEvaluationJob(input: EvaluationJobInput, key: string) {
  return evalFetch<EvaluationJob>('/v1/jobs', { method: 'POST', body: JSON.stringify(input), key });
}

export function getEvaluationJob(id: string) {
  return evalFetch<EvaluationJob>('/v1/jobs/' + serviceId(id));
}
