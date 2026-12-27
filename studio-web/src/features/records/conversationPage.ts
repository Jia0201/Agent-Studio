import { api, type Conversation } from '@/shared/api/client';

import { conversationPageSchema, type ConversationPage } from '@agent-studio/contracts/legacy/model-conversations';

export async function conversationPage(params:URLSearchParams, signal:AbortSignal): Promise<ConversationPage> {
  const page = Number(params.get('page')), pageSize = Number(params.get('pageSize'));
  const data = await api<ConversationPage | Conversation[]>('/conversations?' + params, { signal, cache:'no-store' });
  // During rolling upgrades only the old service returns an array of recent conversations.
  if (Array.isArray(data)) {
    const needle = params.get('search')?.toLowerCase() ?? '';
    const from = Date.parse(params.get('from') ?? ''), to = Date.parse(params.get('to') ?? '');
    const matches = data.filter(row => {
      const at = Date.parse(row.createdAt);
      return !(at<from || at>to) && [row.id,row.title].some(text=>text.toLowerCase().includes(needle));
    });
    return {page,pageSize,total:matches.length,items:matches.slice((page-1)*pageSize,page*pageSize)};
  }
  const result = conversationPageSchema.safeParse(data);
  if (!result.success || result.data.page !== page || result.data.pageSize !== pageSize)
    throw new Error('对话分页响应无效');
  return result.data;
}
