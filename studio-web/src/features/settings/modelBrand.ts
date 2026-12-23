const aliases = {
  qwen: /千问|千文|百炼|阿里云|(?:^|[^a-z0-9])(?:qwen|qwq|dashscope)(?![a-z])/,
  deepseek: /深度求索|(?:^|[^a-z0-9])deep[- ]?seek(?![a-z])/,
  glm: /智谱|(?:^|[^a-z0-9])(?:zhipu(?:ai)?|(?:chat)?glm)(?![a-z])/,
  xiaomi: /小米|(?:^|[^a-z0-9])(?:xiaomi(?:mimo)?|mimo)(?![a-z])/,
  openai: /(?:^|[^a-z0-9])(?:openai|(?:chat)?gpt|o[134](?!\d)|dall[- ]?e)(?![a-z])/,
  google: /谷歌|(?:^|[^a-z0-9])(?:gemini|google)(?![a-z])/,
  anthropic: /(?:^|[^a-z0-9])(?:anthropic|claude)(?![a-z])/,
  kimi: /月之暗面|(?:^|[^a-z0-9])(?:kimi|moonshot(?:ai)?)(?![a-z])/,
  minimax: /海螺|稀宇|(?:^|[^a-z0-9])mini[- ]?max(?![a-z])/,
  doubao: /豆包|火山方舟|(?:^|[^a-z0-9])(?:doubao|volcengine)(?![a-z])/,
};

type Provider = keyof typeof aliases;
export type ModelBrand = Provider | 'generic';
const providers = Object.keys(aliases) as Provider[];

function matchName(name: string) {
  const normalized = name.normalize('NFKC').toLowerCase();
  return providers.find(provider => aliases[provider].test(normalized));
}

// An OpenAI-compatible protocol does not identify the model's brand.
export function modelBrand(model: {
  catalogProviderId?: string | null;
  name: string;
  config: { model: string };
}): ModelBrand {
  return providers.find(id => id === model.catalogProviderId)
    ?? matchName(model.name)
    ?? matchName(model.config.model)
    ?? 'generic';
}
