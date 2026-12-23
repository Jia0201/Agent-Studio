import { useMemo, useState, type ReactNode } from 'react';
import { FileText, Play, RotateCcw, Settings2 } from 'lucide-react';
import { WorkbenchTopbar, type WorkbenchTopbarProps } from '@/layout/WorkbenchTopbar';
import { errorText, post, type Deployment } from '@/shared/api/client';
import { Button, ErrorMessage } from '@/shared/ui';
import { ModelPicker, type ModelOption } from './ModelPicker';
import { DecisionAdvanced } from './components/DecisionAdvanced';
import { choiceQuestion, DecisionChoice, emptyChoice, exampleChoice } from './components/DecisionChoice';
import { DecisionResults, type DecisionResponse } from './components/DecisionResults';
import { buildQuestionsPayload, instantiateScenario, SCENARIOS, validateQuestions } from './decisionDraft';
import './components/decision.css';

export function DecisionWorkbench({
  topbar,
  modalities,
  deployments,
  onConfigure,
}: {
  topbar: WorkbenchTopbarProps;
  modalities?: ReactNode;
  deployments: Deployment[];
  onConfigure: () => void;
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
  const [advanced, setAdvanced] = useState(false);
  const [scenario, setScenario] = useState(() => instantiateScenario(SCENARIOS[0]));
  const [choice, setChoice] = useState(emptyChoice);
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

  const hasInput = Boolean(choice.query || choice.description || choice.options.some(Boolean));
  const questions = advanced ? scenario.questions : [choiceQuestion(choice)];
  const query = (advanced ? scenario.state : choice.query).trim();

  const resetFeedback = () => {
    setResult(undefined);
    setError('');
  };

  const runDecision = async () => {
    if (busy || !selectedDeployment) return;
    if (!query) return setError('请输入用户 Query。');
    if (new TextEncoder().encode(JSON.stringify(query)).length > 65536) {
      return setError('用户 Query 超过 64 KB，请缩短后再运行。');
    }
    if (!advanced) {
      if (!choice.description.trim()) return setError('请填写决策描述。');
      const values = choice.options.map(option => option.trim());
      const missing = values.indexOf('');
      if (missing >= 0) return setError('请填写第 ' + (missing + 1) + ' 个候选项。');
      if (new Set(values).size !== values.length) return setError('候选项重复，请修改或删除重复项。');
    }
    const problem = validateQuestions(questions);
    if (problem) return setError(problem);

    setBusy(true);
    resetFeedback();
    try {
      const response = await post<DecisionResponse>('/decision/run', {
        deploymentId: selectedDeployment.id,
        state: query,
        questions: buildQuestionsPayload(questions),
      });
      if (!advanced && !questions[0].options.some(item => item.key === response.answers?.decision?.choice)) {
        setError('模型没有返回有效的候选项，请检查决策描述和选项。');
        return;
      }
      setResult(response);
    } catch (cause) {
      setError(errorText(cause));
    } finally {
      setBusy(false);
    }
  };

  return (
    <section className="chat-page decision-page" aria-label="决策 JEV">
      <WorkbenchTopbar
        {...topbar}
        testId="chat-topbar"
        modes={
          <>
            {modalities}
            <span className="topbar-mode-divider" aria-hidden="true" />
            <div className="segment" role="group" aria-label="决策模式">
              {([['单选决策', false], ['高级模式', true]] as const).map(([label, isAdvanced]) => (
                <button key={label} type="button" aria-pressed={advanced === isAdvanced}
                  className={advanced === isAdvanced ? 'active' : ''} disabled={busy}
                  onClick={() => {
                    if (advanced === isAdvanced) return;
                    resetFeedback();
                    setAdvanced(isAdvanced);
                  }}>
                  {label}
                </button>
              ))}
            </div>
            <div className="playground-pickers">
              {selectedDeployment ? (
                <ModelPicker side="A" showSide={false} value={selectedDeployment.id}
                  options={decisionModelOptions} disabled={busy}
                  onChange={id => {
                    if (id !== selectedDeployment.id) resetFeedback();
                    setDeploymentId(id);
                  }} />
              ) : (
                <Button onClick={onConfigure}><Settings2 />配置 JEV 模型</Button>
              )}
            </div>
          </>
        }
      >
        {selectedDeployment && (
          <Button onClick={onConfigure} disabled={busy}><Settings2 />配置模型</Button>
        )}
        {advanced ? (
          <Button disabled={busy} onClick={() => {
            resetFeedback();
            setScenario(instantiateScenario(SCENARIOS[0]));
          }}><RotateCcw />重置示例</Button>
        ) : (
          <Button disabled={busy} onClick={() => {
            resetFeedback();
            setChoice(hasInput ? emptyChoice : exampleChoice);
          }}>{hasInput ? <RotateCcw /> : <FileText />}{hasInput ? '清空输入' : '填入示例'}</Button>
        )}
      </WorkbenchTopbar>

      <div className="decision-split">
        <div className="decision-builder">
          <fieldset className="decision-fields" disabled={busy}>
            {advanced ? (
              <DecisionAdvanced draft={scenario} model={selectedDeployment?.config.model}
                onChange={value => { resetFeedback(); setScenario(value); }} />
            ) : (
              <DecisionChoice draft={choice} onChange={value => { resetFeedback(); setChoice(value); }} />
            )}
          </fieldset>
          <div className="decision-run-footer">
            <ErrorMessage message={error} />
            <Button variant="default" className="decision-run-btn" loading={busy} loadingLabel="决策中…"
              title={selectedDeployment ? undefined : '请先配置 JEV 模型'}
              disabled={busy || !selectedDeployment} onClick={() => void runDecision()}>
              <Play />运行决策
            </Button>
          </div>
        </div>

        <DecisionResults busy={busy} result={result?.deploymentId === selectedDeployment?.id ? result : undefined}
          choice={advanced ? undefined : questions[0]} />
      </div>
    </section>
  );
}
