import { Plus, Sparkles, Trash2 } from 'lucide-react';
import { pretty } from '@/shared/api/client';
import { Button, Field, Input, Select, Textarea } from '@/shared/ui';
import {
  buildQuestionsPayload, instantiateScenario, makeUid, SCENARIOS,
  type DecisionQuestionType, type QuestionDraft,
} from '../decisionDraft';

function nextKey(prefix: string, keys: string[]) {
  const existing = new Set(keys.map(key => key.trim()));
  let index = keys.length + 1;
  while (existing.has(prefix + '_' + index)) index++;
  return prefix + '_' + index;
}

type ScenarioDraft = ReturnType<typeof instantiateScenario>;

export function DecisionAdvanced({draft, model, onChange}: {
  draft: ScenarioDraft;
  model?: string;
  onChange: (next: ScenarioDraft) => void;
}) {
  const { state: stateText, questions } = draft;
  const setQuestions = (edit: (items: QuestionDraft[]) => QuestionDraft[]) =>
    onChange({...draft, questions:edit(questions)});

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
        id: nextKey(type, prev.map(q => q.id)),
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

  return (
    <>
      <section className="decision-card">
        <div className="decision-presets" role="group" aria-label="快速测试场景">
          <span className="hint">示例场景</span>
          {SCENARIOS.map((scenario) => (
            <button
              key={scenario.id}
              type="button"
              className="decision-preset-chip"
              onClick={() => onChange(instantiateScenario(scenario))}
            >
              {scenario.label}
            </button>
          ))}
        </div>
      </section>

      <section className="decision-card">
        <div className="decision-card-head">
          <span className="decision-card-title">用户 Query</span>
        </div>
        <Textarea
          aria-label="用户 Query"
          rows={4}
          value={stateText}
          onChange={(event) => onChange({...draft, state:event.target.value})}
        />
      </section>

      <section className="decision-card">
        <div className="decision-card-head">
          <span className="decision-card-title">
            <Sparkles />
            判断问题（{questions.length}）
          </span>
          <div className="row-actions">
            <Button size="sm" variant="ghost" disabled={questions.length >= 32} onClick={() => addQuestion('choice')}>
              <Plus />
              单选
            </Button>
            <Button size="sm" variant="ghost" disabled={questions.length >= 32} onClick={() => addQuestion('score')}>
              <Plus />
              评分
            </Button>
            <Button size="sm" variant="ghost" disabled={questions.length >= 32} onClick={() => addQuestion('noul')}>
              <Plus />
              是非概率
            </Button>
          </div>
        </div>

        {questions.map((q) => (
          <div key={q.uid} className="decision-question-item">
            <div className="decision-question-top">
              <Field label="问题标识">
                <Input
                  aria-label="问题标识"
                  value={q.id}
                  maxLength={64}
                  placeholder="route"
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
                  <option value="choice">单选</option>
                  <option value="score">评分</option>
                  <option value="noul">是非概率</option>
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

            <Field label="决策描述">
              <Input
                aria-label="判断问题"
                value={q.instructions}
                maxLength={2000}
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
                  <span className="hint">候选项（至少 2 项）</span>
                  <Button
                    size="sm"
                    variant="ghost"
                    disabled={q.options.length >= 255}
                    onClick={() =>
                      updateQuestion(q.uid, {
                        options: [
                          ...q.options,
                          {
                            key: nextKey('opt', q.options.map(option => option.key)),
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
                      placeholder="判断标准"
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
                  <span className="hint">评分从低到高（2–10 级）</span>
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

          </div>
        ))}
      </section>

      <details className="decision-json-details">
        <summary>请求预览</summary>
        <pre>{pretty({model, state:stateText.trim(), questions:buildQuestionsPayload(questions)})}</pre>
      </details>

    </>
  );
}
