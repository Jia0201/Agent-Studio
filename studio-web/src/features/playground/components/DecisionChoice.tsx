import { useRef } from 'react';
import { Plus, X } from 'lucide-react';
import { Button, Field, Input, Textarea } from '@/shared/ui';
import type { QuestionDraft } from '../decisionDraft';

export type ChoiceDraft = { query: string; description: string; options: string[] };

export const emptyChoice: ChoiceDraft = { query: '', description: '', options: ['', ''] };

export const exampleChoice: ChoiceDraft = {
  query: '我上周买的耳机还没收到，能帮我查一下到哪了吗？',
  description: '根据用户的主要诉求，选择最适合处理这条消息的客服。',
  options: ['售前咨询', '物流查询', '退换货服务'],
};

export function choiceQuestion(draft: ChoiceDraft): QuestionDraft {
  return {
    uid: 'decision',
    id: 'decision',
    type: 'choice',
    instructions: draft.description,
    options: draft.options.map((description, i) => ({ key: 'option_' + (i + 1), description })),
    levels: [],
  };
}

export function DecisionChoice({draft, onChange}: {
  draft: ChoiceDraft;
  onChange: (next: ChoiceDraft) => void;
}) {
  const inputs = useRef<(HTMLInputElement | null)[]>([]);
  const {options} = draft;
  const setOptions = (values: string[]) => onChange({...draft, options: values});
  const focusRow = (index: number) => requestAnimationFrame(() => inputs.current[index]?.focus());
  const addRow = () => {
    if (options.length >= 255) return;
    setOptions([...options, '']);
    focusRow(options.length);
  };

  return (
    <div className="decision-choice">
      <Field label="用户 Query">
        <Textarea rows={3} aria-label="用户 Query"
          value={draft.query} onChange={event => onChange({...draft, query:event.target.value})} />
      </Field>
      <Field label="决策描述">
        <Textarea rows={3} aria-label="决策描述" maxLength={2000}
          value={draft.description} onChange={event => onChange({...draft, description:event.target.value})} />
      </Field>
      <div className="decision-options" role="group" aria-label="候选项">
        <div className="decision-card-head">
          <span className="decision-card-title">候选项</span>
          <span className="hint">至少 2 项</span>
        </div>
        {options.map((value, index) => (
          <div className="decision-option" key={index}>
            <span aria-hidden="true">{index + 1}</span>
            <Input ref={el => { inputs.current[index] = el; }} aria-label={'候选项 ' + (index + 1)}
              maxLength={500} value={value}
              onChange={event => setOptions(options.map((item, i) => i === index ? event.target.value : item))}
              onKeyDown={event => {
                if (event.key !== 'Enter' || event.nativeEvent.isComposing) return;
                event.preventDefault();
                if (index < options.length - 1) focusRow(index + 1);
                else if (value.trim()) addRow();
              }} />
            {options.length > 2 && (
              <Button size="icon" variant="ghost" aria-label={'删除候选项 ' + (index + 1)}
                onClick={() => {
                  setOptions(options.filter((_, i) => i !== index));
                  focusRow(Math.min(index, options.length - 2));
                }}>
                <X />
              </Button>
            )}
          </div>
        ))}
        <Button className="decision-add-option" size="sm" variant="ghost"
          disabled={options.length >= 255} onClick={addRow}><Plus />添加候选项</Button>
      </div>
    </div>
  );
}
