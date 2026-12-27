import { operationLabels, type Operation } from '@agent-studio/contracts/legacy/index';

export type LiveModel = { id: string; operations: Operation[] };

const aliases: Record<Operation, string[]> = {
  chat: ['text', 'vision', '语言', '对话', '文本', '视觉'],
  image: ['图像', '图片'],
  'image-edit': ['图片编辑'],
  video: ['视频'],
  tts: ['audio', 'speech', '音频'],
  asr: ['audio', 'transcribe', '音频'],
  embedding: ['向量', '嵌入', '向量化'],
  rerank: ['重排', '重排序', '精排'],
  decision: ['决策', 'jev'],
};

const normalize = (s: string) => s.toLowerCase().replace(/[\s_./:@+-]+/g, '');

// Keep the directory's newest-first ordering within each group of equally relevant results.
export function searchModels(models: LiveModel[], search: string) {
  const raw = search.trim().toLowerCase();
  if (!raw) return models;
  const query = normalize(raw);
  if (!query) return models.filter(({ id }) => id.toLowerCase().includes(raw));
  const groups: LiveModel[][] = [[], [], [], []];
  for (const model of models) {
    const id = normalize(model.id);
    const tokens = model.id.toLowerCase().split(/[\s_./:@+-]+/);
    const terms = model.operations.flatMap(op => [op, operationLabels[op] ?? op, ...(aliases[op] ?? [])]);
    if (id === query) groups[0].push(model);
    else if (id.startsWith(query) || tokens.some(token => token.startsWith(query))) groups[1].push(model);
    else if (terms.some(term => normalize(term).startsWith(query))) groups[2].push(model);
    else if (id.includes(query) || terms.some(term => normalize(term).includes(query))) groups[3].push(model);
  }
  return groups.flat();
}
