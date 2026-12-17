import { useMemo, useState, type ReactNode } from 'react';
import {
  GitBranch,
  Play,
  Plus,
  RotateCcw,
  Sparkles,
  Trash2,
} from 'lucide-react';
import {
  WorkbenchTopbar,
  type WorkbenchTopbarProps,
} from '@/layout/WorkbenchTopbar';
import {
  errorText,
  post,
  pretty,
  type Deployment,
} from '@/shared/api/client';
import {
  Button,
  Empty,
  ErrorMessage,
  Field,
  Input,
  Select,
  Textarea,
} from '@/shared/ui';
import { ModelPicker, type ModelOption } from './ModelPicker';
import './components/decision.css';

type DecisionQuestionType = 'choice' | 'score' | 'noul';

type ChoiceOptionRow = { key: string; description: string };

type QuestionDraft = {
  uid: string;
  id: string;
  type: DecisionQuestionType;
  instructions: string;
  options: ChoiceOptionRow[];
  levels: string[];
};

type DecisionAnswer = {
  type?: string;
  choice?: string;
  score?: number;
  noul?: number;
  confidence?: number;
  probabilities?: Record<string, number>;
  legend?: Record<string, string>;
};

type DecisionResponse = {
  deploymentId: string;
  requestedModel: string;
  model: string | null;
  answers: Record<string, DecisionAnswer>;
  usage: { input_tokens?: number; output_tokens?: number } | null;
  latencyMs: number;
  endpointUrl: string;
  requestPayload: unknown;
  rawResponse: unknown;
};

type DecisionScenario = {
  id: string;
  label: string;
  state: string;
  questions: Omit<QuestionDraft, 'uid'>[];
};

const SCENARIOS: DecisionScenario[] = [
  {
    id: 'support-routing',
    label: '售后路由判定',
    state: '用户：我的订单 2026121501 已经三天没更新物流了，如果明天还不到就帮我直接退款。',
    questions: [
      {
        id: 'route',
        type: 'choice',
        instructions: '应该将这条用户消息路由给哪类处理成员？',
        options: [
          { key: 'order', description: '订单查询、物流进度与退款售后问题' },
          { key: 'knowledge', description: '通用规则、政策或产品知识咨询' },
          { key: 'clarify', description: '诉求不明确，需要先向用户追问澄清' },
        ],
        levels: ['低', '中', '高'],
      },
      {
        id: 'urgency',
        type: 'score',
        instructions: '评估该工单的紧急程度',
        options: [
          { key: 'a', description: '选项 A' },
          { key: 'b', description: '选项 B' },
        ],
        levels: ['低优先级（常规咨询）', '中优先级（需当日跟进）', '高优先级（有流失或退款风险）'],
      },
      {
        id: 'mentions_refund',
        type: 'noul',
        instructions: '用户是否明确表达了退款意图？',
        options: [
          { key: 'a', description: '选项 A' },
          { key: 'b', description: '选项 B' },
        ],
        levels: ['低', '中', '高'],
      },
    ],
  },
  {
    id: 'risk-review',
    label: '内容与风控审核',
    state: '待审内容：限时内部返现活动，点击外部短链填写银行卡号即可领取 500 元补贴。',
    questions: [
      {
        id: 'action',
        type: 'choice',
        instructions: '这条内容应执行哪种审核动作？',
        options: [
          { key: 'block', description: '高风险诈骗或诱导敏感信息，直接拦截' },
          { key: 'review', description: '存在疑似风险，转人工复核' },
          { key: 'pass', description: '正常合规内容，允许放行' },
        ],
        levels: ['安全', '可疑', '高危'],
      },
      {
        id: 'is_phishing',
        type: 'noul',
        instructions: '是否包含诱导填写财务/敏感账号信息的钓鱼特征？',
        options: [
          { key: 'a', description: '选项 A' },
          { key: 'b', description: '选项 B' },
        ],
        levels: ['低', '中', '高'],
      },
    ],
  },
];

let nextUid = 1;
const makeUid = () => `q-${nextUid++}`;

function instantiateScenario(scenario: DecisionScenario): {
  state: string;
  questions: QuestionDraft[];
} {
  return {
    state: scenario.state,
    questions: scenario.questions.map((item) => ({
      ...item,
      uid: makeUid(),
      options: item.options.map((opt) => ({ ...opt })),
      levels: [...item.levels],
    })),
  };
}

function buildQuestionsPayload(questions: QuestionDraft[]) {
  const payload: Record<string, unknown> = {};
  for (const q of questions) {
    const key = q.id.trim();
    if (!key) continue;
    if (q.type === 'choice') {
      const criteria: Record<string, string> = {};
      for (const opt of q.options) {
        if (opt.key.trim() && opt.description.trim()) {
          criteria[opt.key.trim()] = opt.description.trim();
        }
      }
      payload[key] = {
        type: 'choice',
        instructions: q.instructions.trim(),
        criteria,
      };
    } else if (q.type === 'score') {
      payload[key] = {
        type: 'score',
        instructions: q.instructions.trim(),
        criteria: q.levels.map((l) => l.trim()).filter(Boolean),
      };
    } else {
      payload[key] = {
        type: 'noul',
        instructions: q.instructions.trim(),
      };
    }
  }
  return payload;
}

export function DecisionWorkbench({
  topbar,
  modalities,
  deployments,
  onConfigure,
  notify,
}: {
  topbar: WorkbenchTopbarProps;
  modalities?: ReactNode;
  deployments: Deployment[];
  onConfigure: () => void;
  notify: (message: string) => void;
}) {
  const decisionModels = useMemo(
    () =>
      deployments.filter(
        (item) =>
          (item.available ?? true) &&
          (item.protocol === 'jev' ||
            item.config.capabilities.operations.includes('decision'))
      ),
    [deployments]
  );

  const [deploymentId, setDeploymentId] = useState('');
  const initial = useMemo(() => instantiateScenario(SCENARIOS[0]), []);
  const [stateText, setStateText] = useState(initial.state);
  const [questions, setQuestions] = useState<QuestionDraft[]>(initial.questions);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [result, setResult] = useState<DecisionResponse>();

  const selectedDeployment =
    decisionModels.find((item) => item.id === deploymentId) ?? decisionModels[0];

  const decisionModelOptions: ModelOption[] = useMemo(
    () =>
      decisionModels.map((item) => ({
        id: item.id,
        name: item.name,
        model: item.config.model,
        provider: item.sourceName ?? 'Jev 结构化决策',
      })),
    [decisionModels]
  );

  const requestPreview = useMemo(
    () => ({
      model: selectedDeployment?.config.model ?? 'jev-latest',
      state: stateText,
      questions: buildQuestionsPayload(questions),
    }),
    [selectedDeployment?.config.model, stateText, questions]
  );

  const applyScenario = (scenario: DecisionScenario) => {
    const next = instantiateScenario(scenario);
    setStateText(next.state);
    setQuestions(next.questions);
    setResult(undefined);
    setError('');
  };

  const updateQuestion = (uid: string, patch: Partial<QuestionDraft>) => {
    setQuestions((prev) =>
      prev.map((item) => (item.uid === uid ? { ...item, ...patch } : item))
    );
  };

  const addQuestion = (type: DecisionQuestionType) => {
    setQuestions((prev) => [
      ...prev,
      {
        uid: makeUid(),
        id: `${type}_${prev.length + 1}`,
        type,
        instructions: '',
        options: [
          { key: 'option_a', description: '选项 A 说明' },
          { key: 'option_b', description: '选项 B 说明' },
        ],
        levels: ['低', '中', '高'],
      },
    ]);
  };

  const runDecision = async () => {
    if (!selectedDeployment) {
      setError('请先在「模型管理」新增协议为 Jev 结构化决策的模型。');
      return;
    }
    if (!stateText.trim()) {
      setError('请输入待判断的 State 内容。');
      return;
    }
    const questionsPayload = buildQuestionsPayload(questions);
    if (Object.keys(questionsPayload).length === 0) {
      setError('请至少配置一个结构化问题。');
      return;
    }
    setBusy(true);
    setError('');
    try {
      const response = await post<DecisionResponse>('/decision/run', {
        deploymentId: selectedDeployment.id,
        state: stateText.trim(),
        questions: questionsPayload,
      });
      setResult(response);
      notify(`决策完成（${response.latencyMs} ms）`);
    } catch (cause) {
      setError(errorText(cause));
    } finally {
      setBusy(false);
    }
  };

  return (
    <section className="decision-page" aria-label="决策 JEV 测试台">
      <WorkbenchTopbar
        {...topbar}
        modes={modalities}
      >
        <Button
          variant="ghost"
          disabled={busy}
          onClick={() => applyScenario(SCENARIOS[0])}
        >
          <RotateCcw />
          重置示例
        </Button>
      </WorkbenchTopbar>

      <div className="decision-split">
        <div className="decision-builder">
          <section className="decision-card">
            <div className="decision-card-head">
              <span className="decision-card-title">
                <GitBranch />
                JEV 模型连接
              </span>
              <Button variant="ghost" size="sm" onClick={onConfigure}>
                配置 JEV 模型
              </Button>
            </div>
            {decisionModels.length > 0 ? (
              <ModelPicker
                side="A"
                showSide={false}
                value={selectedDeployment?.id}
                options={decisionModelOptions}
                disabled={busy}
                onChange={setDeploymentId}
              />
            ) : (
              <div className="decision-note">
                尚未配置 JEV 决策模型。前往「模型管理 → 新增模型 → 自定义模型」，协议选择
                <strong> Jev 结构化决策 (TypeSafe AI)</strong> 即可接入。
              </div>
            )}
            <div className="decision-presets" role="group" aria-label="快速测试场景">
              <span className="hint">示例场景：</span>
              {SCENARIOS.map((scenario) => (
                <button
                  key={scenario.id}
                  type="button"
                  className="decision-preset-chip"
                  onClick={() => applyScenario(scenario)}
                >
                  {scenario.label}
                </button>
              ))}
            </div>
          </section>

          <section className="decision-card">
            <div className="decision-card-head">
              <span className="decision-card-title">输入状态（State）</span>
              <span className="hint">独立决策接口，不使用 Temperature 采样参数</span>
            </div>
            <Textarea
              aria-label="输入状态 State"
              rows={4}
              value={stateText}
              onChange={(event) => setStateText(event.target.value)}
              placeholder="输入待判定的用户消息、工单上下文或结构化文本…"
            />
          </section>

          <section className="decision-card">
            <div className="decision-card-head">
              <span className="decision-card-title">
                <Sparkles />
                结构化问题（Questions · {questions.length}）
              </span>
              <div className="row-actions">
                <Button size="sm" variant="ghost" onClick={() => addQuestion('choice')}>
                  <Plus />
                  Choice
                </Button>
                <Button size="sm" variant="ghost" onClick={() => addQuestion('score')}>
                  <Plus />
                  Score
                </Button>
                <Button size="sm" variant="ghost" onClick={() => addQuestion('noul')}>
                  <Plus />
                  Noul
                </Button>
              </div>
            </div>

            {questions.map((q) => (
              <div key={q.uid} className="decision-question-item">
                <div className="decision-question-top">
                  <Field label="问题标识 (Key)">
                    <Input
                      aria-label="问题标识"
                      value={q.id}
                      maxLength={64}
                      placeholder="如：route"
                      onChange={(event) =>
                        updateQuestion(q.uid, { id: event.target.value })
                      }
                    />
                  </Field>
                  <Field label="判断类型">
                    <Select
                      aria-label="判断类型"
                      value={q.type}
                      onChange={(event) =>
                        updateQuestion(q.uid, {
                          type: event.target.value as DecisionQuestionType,
                        })
                      }
                    >
                      <option value="choice">Choice · 多选</option>
                      <option value="score">Score · 评分</option>
                      <option value="noul">Noul · 是非概率</option>
                    </Select>
                  </Field>
                  <Button
                    size="icon"
                    variant="ghost"
                    aria-label={`删除问题 ${q.id}`}
                    disabled={questions.length <= 1}
                    onClick={() =>
                      setQuestions((prev) =>
                        prev.filter((item) => item.uid !== q.uid)
                      )
                    }
                  >
                    <Trash2 />
                  </Button>
                </div>

                <Field label="判断问题（Instructions）">
                  <Input
                    aria-label="判断问题"
                    value={q.instructions}
                    maxLength={2000}
                    placeholder="描述需要模型判定的明确问题…"
                    onChange={(event) =>
                      updateQuestion(q.uid, {
                        instructions: event.target.value,
                      })
                    }
                  />
                </Field>

                {q.type === 'choice' && (
                  <div className="decision-criteria-list">
                    <div className="decision-card-head">
                      <span className="hint">候选选项与判断标准（至少 2 项）</span>
                      <Button
                        size="sm"
                        variant="ghost"
                        onClick={() =>
                          updateQuestion(q.uid, {
                            options: [
                              ...q.options,
                              {
                                key: `opt_${q.options.length + 1}`,
                                description: '',
                              },
                            ],
                          })
                        }
                      >
                        <Plus />
                        添加选项
                      </Button>
                    </div>
                    {q.options.map((opt, idx) => (
                      <div key={idx} className="decision-criteria-row">
                        <Input
                          aria-label={`选项名 ${idx + 1}`}
                          value={opt.key}
                          placeholder="选项键"
                          onChange={(event) => {
                            const next = q.options.map((item, i) =>
                              i === idx
                                ? { ...item, key: event.target.value }
                                : item
                            );
                            updateQuestion(q.uid, { options: next });
                          }}
                        />
                        <Input
                          aria-label={`判断标准 ${idx + 1}`}
                          value={opt.description}
                          placeholder="该选项的判断标准说明"
                          onChange={(event) => {
                            const next = q.options.map((item, i) =>
                              i === idx
                                ? { ...item, description: event.target.value }
                                : item
                            );
                            updateQuestion(q.uid, { options: next });
                          }}
                        />
                        <Button
                          size="icon"
                          variant="ghost"
                          aria-label={`删除选项 ${idx + 1}`}
                          disabled={q.options.length <= 2}
                          onClick={() =>
                            updateQuestion(q.uid, {
                              options: q.options.filter((_, i) => i !== idx),
                            })
                          }
                        >
                          <Trash2 />
                        </Button>
                      </div>
                    ))}
                  </div>
                )}

                {q.type === 'score' && (
                  <div className="decision-criteria-list">
                    <div className="decision-card-head">
                      <span className="hint">有序评分等级（2 – 10 级，由低到高）</span>
                      <Button
                        size="sm"
                        variant="ghost"
                        disabled={q.levels.length >= 10}
                        onClick={() =>
                          updateQuestion(q.uid, {
                            levels: [...q.levels, `等级 ${q.levels.length}`],
                          })
                        }
                      >
                        <Plus />
                        添加等级
                      </Button>
                    </div>
                    {q.levels.map((level, idx) => (
                      <div key={idx} className="decision-score-row">
                        <span className="decision-score-index">{idx}</span>
                        <Input
                          aria-label={`等级 ${idx} 说明`}
                          value={level}
                          placeholder={`第 ${idx} 级评分标准`}
                          onChange={(event) => {
                            const next = q.levels.map((item, i) =>
                              i === idx ? event.target.value : item
                            );
                            updateQuestion(q.uid, { levels: next });
                          }}
                        />
                        <Button
                          size="icon"
                          variant="ghost"
                          aria-label={`删除等级 ${idx}`}
                          disabled={q.levels.length <= 2}
                          onClick={() =>
                            updateQuestion(q.uid, {
                              levels: q.levels.filter((_, i) => i !== idx),
                            })
                          }
                        >
                          <Trash2 />
                        </Button>
                      </div>
                    ))}
                  </div>
                )}

                {q.type === 'noul' && (
                  <p className="hint">
                    Noul 返回 0 – 1 之间的为真概率，不额外生成独立的 confidence 字段。
                  </p>
                )}
              </div>
            ))}
          </section>

          <details className="decision-json-details">
            <summary>请求体预览（POST /v1/systemone）</summary>
            <pre>{pretty(requestPreview)}</pre>
          </details>

          <ErrorMessage message={error} />

          <div className="decision-run-footer">
            <Button
              variant="default"
              className="decision-run-btn"
              loading={busy}
              loadingLabel="决策判定中…"
              disabled={busy || !selectedDeployment}
              onClick={() => void runDecision()}
            >
              <Play />
              运行决策测试
            </Button>
          </div>
        </div>

        <section className="decision-results" aria-label="结构化决策结果">
          <div className="media-output-head">
            <div className="media-output-title">
              <span className="media-output-badge">
                <GitBranch />
              </span>
              <h2>结构化决策结果</h2>
            </div>
            {result && (
              <span className="media-output-count">
                {Object.keys(result.answers).length} 项判定
              </span>
            )}
          </div>

          {result ? (
            <>
              <div className="decision-summary-bar">
                <span>
                  实际模型：<strong>{result.model ?? '未知（未返回）'}</strong>
                </span>
                <span>
                  耗时：<strong>{result.latencyMs} ms</strong>
                </span>
                <span>
                  输入 Token：
                  <strong>
                    {result.usage?.input_tokens != null
                      ? result.usage.input_tokens
                      : '未知'}
                  </strong>
                </span>
                <span>
                  输出 Token：
                  <strong>
                    {result.usage?.output_tokens != null
                      ? result.usage.output_tokens
                      : '未知'}
                  </strong>
                </span>
              </div>

              {Object.entries(result.answers).map(([key, answer]) => {
                const kind =
                  answer.type === 'choice' || answer.choice !== undefined
                    ? 'choice'
                    : answer.type === 'score' || answer.score !== undefined
                      ? 'score'
                      : 'noul';
                const entries = answer.probabilities
                  ? Object.entries(answer.probabilities).sort(
                      (a, b) => b[1] - a[1]
                    )
                  : [];

                return (
                  <article key={key} className="decision-answer-card">
                    <div className="decision-answer-head">
                      <span className="decision-answer-key">{key}</span>
                      <span
                        className={`decision-type-pill decision-type-pill--${kind}`}
                      >
                        {kind}
                      </span>
                    </div>

                    {kind === 'choice' && (
                      <>
                        <div className="decision-answer-hero">
                          <span className="decision-winner">
                            {answer.choice ?? '—'}
                          </span>
                          {answer.confidence !== undefined && (
                            <span className="decision-confidence">
                              Confidence{' '}
                              <strong>
                                {(answer.confidence * 100).toFixed(1)}%
                              </strong>
                            </span>
                          )}
                        </div>
                        {entries.length > 0 && (
                          <div className="decision-bars">
                            {entries.map(([opt, prob]) => (
                              <div key={opt} className="decision-bar-row">
                                <span
                                  className="decision-bar-label"
                                  title={opt}
                                >
                                  {opt}
                                </span>
                                <div className="decision-bar-track">
                                  <div
                                    className={`decision-bar-fill ${opt === answer.choice ? 'decision-bar-fill--winner' : ''}`}
                                    style={{
                                      width: `${Math.max(0, Math.min(100, prob * 100))}%`,
                                    }}
                                  />
                                </div>
                                <span className="decision-bar-pct">
                                  {(prob * 100).toFixed(1)}%
                                </span>
                              </div>
                            ))}
                          </div>
                        )}
                      </>
                    )}

                    {kind === 'score' && (
                      <>
                        <div className="decision-answer-hero">
                          <span className="decision-winner">
                            {answer.score !== undefined
                              ? answer.score.toFixed(2)
                              : '—'}
                          </span>
                          {answer.confidence !== undefined && (
                            <span className="decision-confidence">
                              Confidence{' '}
                              <strong>
                                {(answer.confidence * 100).toFixed(1)}%
                              </strong>
                            </span>
                          )}
                        </div>
                        {entries.length > 0 && (
                          <div className="decision-bars">
                            {entries.map(([lvl, prob]) => {
                              const label = answer.legend?.[lvl]
                                ? `${lvl} · ${answer.legend[lvl]}`
                                : `等级 ${lvl}`;
                              return (
                                <div key={lvl} className="decision-bar-row">
                                  <span
                                    className="decision-bar-label"
                                    title={label}
                                  >
                                    {label}
                                  </span>
                                  <div className="decision-bar-track">
                                    <div
                                      className="decision-bar-fill decision-bar-fill--winner"
                                      style={{
                                        width: `${Math.max(0, Math.min(100, prob * 100))}%`,
                                      }}
                                    />
                                  </div>
                                  <span className="decision-bar-pct">
                                    {(prob * 100).toFixed(1)}%
                                  </span>
                                </div>
                              );
                            })}
                          </div>
                        )}
                      </>
                    )}

                    {kind === 'noul' && (
                      <>
                        <div className="decision-answer-hero">
                          <span className="decision-winner">
                            {answer.noul !== undefined
                              ? `${(answer.noul * 100).toFixed(1)}%`
                              : '—'}
                          </span>
                          <span className="hint">
                            为真概率（无独立 confidence 字段）
                          </span>
                        </div>
                        {answer.noul !== undefined && (
                          <div className="decision-bar-track">
                            <div
                              className="decision-bar-fill decision-bar-fill--winner"
                              style={{
                                width: `${Math.max(0, Math.min(100, answer.noul * 100))}%`,
                              }}
                            />
                          </div>
                        )}
                      </>
                    )}
                  </article>
                );
              })}

              <div className="decision-note">
                Confidence 表示分布集中程度，不等同于业务正确率；实际路由阈值请结合业务测试集校准。
              </div>

              <details className="decision-json-details">
                <summary>查看原始请求与响应 JSON</summary>
                <pre>
                  {pretty({
                    endpointUrl: result.endpointUrl,
                    request: result.requestPayload,
                    response: result.rawResponse,
                  })}
                </pre>
              </details>
            </>
          ) : (
            <Empty title="等待运行决策测试">
              <p>
                在左侧填写 State 与结构化问题（Choice / Score / Noul），点击「运行决策测试」查看真实返回结果与概率分布。
              </p>
              {decisionModels.length === 0 && (
                <Button variant="default" onClick={onConfigure}>
                  前往配置 JEV 模型
                </Button>
              )}
            </Empty>
          )}
        </section>
      </div>
    </section>
  );
}
