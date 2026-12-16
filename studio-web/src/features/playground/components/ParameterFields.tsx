import {
  parametersSchema,
  type Parameters,
} from '@agent-studio/contracts/legacy/index';
import { parameterNames, pretty } from '@/shared/api/client';
import { Field, Input, Select, Textarea } from '@/shared/ui';

type ChoiceOption = { value: string; label: string };

const numericRanges: Partial<
  Record<keyof Parameters, { min: number; max: number; step?: number }>
> = {
  temperature: { min: 0, max: 2, step: 0.1 },
  max_tokens: { min: 1, max: 131072, step: 1 },
  top_p: { min: 0, max: 1, step: 0.05 },
  top_k: { min: 0, max: 1000000, step: 1 },
  n: { min: 1, max: 4, step: 1 },
  speed: { min: 0.25, max: 4, step: 0.25 },
  dimensions: { min: 1, max: 65536, step: 1 },
  top_n: { min: 1, max: 100, step: 1 },
};

const choiceOptions: Partial<Record<keyof Parameters, ChoiceOption[]>> = {
  thinking_mode: [
    { value: 'enabled', label: '开启（enabled）' },
    { value: 'disabled', label: '关闭（disabled）' },
  ],
  reasoning_effort: [
    { value: 'minimal', label: '最低（minimal）' },
    { value: 'low', label: '低（low）' },
    { value: 'medium', label: '中（medium · 推荐）' },
    { value: 'high', label: '高（high）' },
    { value: 'max', label: '最高（max）' },
  ],
  size: [
    { value: '1024x1024', label: '1024x1024' },
    { value: '1536x1024', label: '1536x1024' },
    { value: '1024x1536', label: '1024x1536' },
    { value: '1280x720', label: '1280x720' },
    { value: '720x1280', label: '720x1280' },
  ],
  quality: [
    { value: 'auto', label: '自动（auto）' },
    { value: 'low', label: '低（low）' },
    { value: 'medium', label: '中（medium）' },
    { value: 'high', label: '高（high）' },
  ],
  response_format: [
    { value: 'mp3', label: 'mp3' },
    { value: 'wav', label: 'wav' },
    { value: 'aac', label: 'aac' },
    { value: 'flac', label: 'flac' },
    { value: 'opus', label: 'opus' },
  ],
  seconds: [
    { value: '4', label: '4 秒' },
    { value: '8', label: '8 秒' },
    { value: '12', label: '12 秒' },
  ],
};

const fieldHints: Partial<Record<keyof Parameters, string>> = {
  temperature: '范围：0 – 2（留空使用模型默认）',
  max_tokens: '范围：1 – 131072，推荐默认 4096（留空使用模型默认）',
  top_p: '范围：0 – 1（留空使用模型默认）',
  top_k: '范围：0 – 1000000（留空使用模型默认）',
  thinking_mode: '控制支持思考模式的模型默认开启或关闭',
  reasoning_effort: '可选 5 档梯度：最低（minimal）→ 低（low）→ 中（medium）→ 高（high）→ 最高（max）',
};

export const RECOMMENDED_PARAMETER_DEFAULTS: Partial<Parameters> = {
  max_tokens: 4096,
  reasoning_effort: 'medium',
  thinking_mode: 'enabled',
};

export function withRecommendedDefaults(
  supported: (keyof Parameters)[],
  current: Parameters
): Parameters {
  const next: Parameters = { ...current };
  for (const key of supported) {
    if (
      next[key] === undefined &&
      RECOMMENDED_PARAMETER_DEFAULTS[key] !== undefined
    ) {
      Object.assign(next, { [key]: RECOMMENDED_PARAMETER_DEFAULTS[key] });
    }
  }
  return next;
}

export function ParameterFields({
  supported,
  value,
  change,
}: {
  supported: (keyof Parameters)[];
  value: Parameters;
  change: (value: Parameters) => void;
}) {
  const set = (key: keyof Parameters, raw: string) => {
    const next = { ...value };
    if (!raw) delete next[key];
    else Object.assign(next, { [key]: numericRanges[key] ? Number(raw) : raw });
    change(next);
  };

  return (
    <div className="stack parameter-fields">
      {supported
        .filter((key) => key !== 'tools')
        .map((key) => (
          <Field
            key={key}
            label={parameterNames[key]}
            hint={fieldHints[key]}
          >
            {key === 'system' ? (
              <Textarea
                aria-label={parameterNames[key]}
                rows={4}
                value={value[key] ?? ''}
                onChange={(event) => set(key, event.target.value)}
                placeholder="使用模型默认值"
              />
            ) : choiceOptions[key] ? (
              <Select
                aria-label={parameterNames[key]}
                value={String(value[key] ?? '')}
                onChange={(event) => set(key, event.target.value)}
              >
                <option value="">模型默认</option>
                {choiceOptions[key]!.map((choice) => (
                  <option key={choice.value} value={choice.value}>
                    {choice.label}
                  </option>
                ))}
              </Select>
            ) : (
              <Input
                aria-label={parameterNames[key]}
                type={numericRanges[key] ? 'number' : 'text'}
                {...numericRanges[key]}
                value={String(value[key] ?? '')}
                onChange={(event) => set(key, event.target.value)}
                placeholder={
                  numericRanges[key]
                    ? `${numericRanges[key]!.min} – ${numericRanges[key]!.max}（留空为模型默认）`
                    : '模型默认'
                }
              />
            )}
          </Field>
        ))}
      {supported.includes('tools') && (
        <details>
          <summary>函数定义 · JSON</summary>
          <p className="hint">仅发送定义、展示厂商返回的调用，不执行函数。</p>
          <Textarea
            aria-label="函数定义 JSON"
            rows={5}
            defaultValue={value.tools ? pretty(value.tools) : ''}
            onBlur={(event) => {
              try {
                const tools: unknown = event.target.value
                  ? JSON.parse(event.target.value)
                  : undefined;
                const next = parametersSchema.parse({ ...value, tools });
                change(next);
                event.target.setCustomValidity('');
              } catch {
                event.target.setCustomValidity('函数定义必须为有效 JSON 数组');
                event.target.reportValidity();
              }
            }}
          />
        </details>
      )}
      {supported.length === 0 && (
        <p className="hint">当前配置未声明可覆盖参数，请在模型配置中管理。</p>
      )}
    </div>
  );
}
