export type DecisionQuestionType = 'choice' | 'score' | 'noul';

export type ChoiceOptionRow = { key: string; description: string };

export type QuestionDraft = {
  uid: string;
  id: string;
  type: DecisionQuestionType;
  instructions: string;
  options: ChoiceOptionRow[];
  levels: string[];
};

export type DecisionScenario = {
  id: string;
  label: string;
  state: string;
  questions: Omit<QuestionDraft, 'uid'>[];
};

export const SCENARIOS: DecisionScenario[] = [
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
export const makeUid = () => `q-${nextUid++}`;

export function instantiateScenario(scenario: DecisionScenario): {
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

// ConfigurationSecrets also checks object keys nested under questions and criteria.
const reservedNames = new Set([
  'apikey', 'xapikey', 'xgoogapikey', 'secretkey', 'authorization', 'proxyauthorization',
  'bearertoken', 'accesstoken', 'refreshtoken', 'clientsecret', 'privatekey', 'password',
  'secret', 'token',
]);

function reservedKey(key: string) {
  return key === '__proto__' || key === 'constructor' || key === 'prototype' ||
    reservedNames.has(key.toLowerCase().replace(/[^a-z0-9]/g, ''));
}

export function validateQuestions(questions: QuestionDraft[]): string {
  if (!questions.length) return '请至少添加一个问题。';
  if (questions.length > 32) return '每次最多提交 32 个问题。';
  const ids = new Set<string>();
  for (const [index, question] of questions.entries()) {
    const label = `第 ${index + 1} 个问题`;
    const id = question.id.trim();
    if (!id) return `请填写${label}的 ID。`;
    if (!/^[A-Za-z0-9_-]{1,64}$/.test(id))
      return `${label}的 ID 只能包含字母、数字、下划线和短横线，最多 64 个字符。`;
    if (reservedKey(id)) return `${label}的 ID 是保留名称，请换一个。`;
    if (ids.has(id)) return `${label}的 ID 与前面的问题重复。`;
    ids.add(id);
    const description = question.instructions.trim();
    if (!description) return `请填写${label}的描述。`;
    if (description.length > 2000) return `${label}的描述最多 2000 个字符。`;

    if (question.type === 'choice') {
      if (question.options.length < 2 || question.options.length > 255)
        return `${label}需要 2 至 255 个选项。`;
      const keys = new Set<string>();
      for (const [i, option] of question.options.entries()) {
        const item = `${label}的第 ${i + 1} 个选项`;
        const key = option.key.trim();
        const text = option.description.trim();
        if (!key) return `${item}缺少名称。`;
        if (key.length > 80) return `${item}的名称最多 80 个字符。`;
        if (reservedKey(key)) return `${item}使用了保留名称，请换一个。`;
        if (keys.has(key)) return `${item}与前面的选项重名。`;
        keys.add(key);
        if (!text) return `${item}缺少说明。`;
        if (text.length > 500) return `${item}的说明最多 500 个字符。`;
      }
    } else if (question.type === 'score') {
      if (question.levels.length < 2 || question.levels.length > 10)
        return `${label}需要 2 至 10 个评分等级。`;
      for (const [i, level] of question.levels.entries()) {
        const text = level.trim();
        if (!text) return `请填写${label}的第 ${i + 1} 个评分等级。`;
        if (text.length > 500) return `${label}的第 ${i + 1} 个评分等级最多 500 个字符。`;
      }
    } else if (question.type !== 'noul') {
      return `${label}的类型无效。`;
    }
  }
  return '';
}

export function buildQuestionsPayload(questions: QuestionDraft[]) {
  // The live preview can render while the user is still editing an invalid draft.
  const payload: Record<string, unknown> = Object.create(null);
  for (const question of questions) {
    const id = question.id.trim();
    if (!id || reservedKey(id) || id in payload) continue;
    const entry = { type: question.type, instructions: question.instructions.trim() };
    if (question.type === 'choice') {
      const criteria: Record<string, string> = Object.create(null);
      for (const option of question.options) {
        const key = option.key.trim();
        if (key && !reservedKey(key) && !(key in criteria)) {
          criteria[key] = option.description.trim();
        }
      }
      payload[id] = { ...entry, criteria };
    } else if (question.type === 'score') {
      payload[id] = { ...entry, criteria: question.levels.map((level) => level.trim()) };
    } else {
      payload[id] = entry;
    }
  }
  return payload;
}
