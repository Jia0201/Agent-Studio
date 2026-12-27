// Sample-only local draft logic. This fixture is never imported by the workbench.
import { clientUuid } from '@/shared/lib/uuid';
import type { RuntimeResource } from '@/features/agents/components/ResourceBinding';
import { emptyDraft, resourceId, resourceFields, type Draft, type Mode, type Session, type Turn } from '@/features/studio/builder/session';
import { executionRequest } from './executionCommands';

function initialFields(text: string) {
  const name = /客服|售后|订单|物流/.test(text) ? '客户服务助手'
    : /营销|文案/.test(text) ? '营销内容助手'
    : /分析|报表/.test(text) ? '业务数据分析助手'
    : /知识|文档/.test(text) ? '知识问答助手' : text.replace(/^(帮我)?创建(一个)?/, '').slice(0, 24).trim() || '业务助手';
  return {
    name,
    systemPrompt: [
      '## 角色', '你是' + name + '，负责完成以下业务任务。',
      '', '## 业务目标', text,
      '', '## 工作要求',
      '1. 先确认用户的目标。信息不足时，先询问缺少的内容。',
      '2. 只使用已授权的资料和工具。无法核实时，说明缺少哪些信息。',
      '3. 先给出结论，再列出依据和可执行的下一步。',
    ].join('\n'),
  };
}

// Local, deterministic draft preview. No model invocation or external tool execution.
export function propose(session: Session, input: string, resources: RuntimeResource[] = []): Session {
  if (session.pending || !input.trim()) return session;
  const command = input.trim().match(/^(?:请|帮我)?(关联|绑定|移除|取消关联|解除绑定)\s*(.+)$/);
  const { text, execution, summary: strategy } = command
    ? { text: input.trim(), execution: undefined, summary: [] }
    : executionRequest(input.trim(), session.draft.execution);
  const first = !session.turns.length || (!session.draft.name && !session.draft.systemPrompt && !session.turns.some(t => t.state === 'applied'));
  const patch: Partial<Draft> = first ? initialFields(text) : {};
  const summary = first ? ['填写 Agent 名称', '整理业务目标和主智能体描述'] : [];
  if (execution) patch.execution = execution;
  const rename = text.match(/(?:命名为|名称改为|改名为|名字改成)[「“"]?([^，。\n」”"]{1,80})/);
  if (rename) {
    patch.name = rename[1].trim();
    summary.push('名称改为「' + patch.name + '」');
  }
  let sensitive = false;
  // Only explicit resource names from the user's available list can be proposed.
  if (command) {
    const removing = ['移除', '取消关联', '解除绑定'].includes(command[1]);
    const names = command[2].replace(/[。！]$/, '').split(/[、，,]|和/).map(value => value.trim());
    for (const r of resources) {
      if (!r.name || !names.includes(r.name) || resources.filter(item => item.name === r.name).length !== 1) continue;
      if (r.type !== 'skill' && r.type !== 'mcp') continue;
      const field = resourceFields[r.type];
      const ids = patch[field] ?? session.draft[field];
      const id = resourceId(r);
      if (ids.includes(id) !== removing || (!removing && ids.length >= 32)) continue;
      patch[field] = removing ? ids.filter(value => value !== id) : [...ids, id];
      summary.push((removing ? '移除' : '关联') + '「' + r.name + '」');
      sensitive ||= r.type !== 'skill' || removing;
    }
  }
  if (!first && text && !summary.length) {
    patch.systemPrompt = [session.draft.systemPrompt, '## 补充要求\n' + text].filter(Boolean).join('\n\n');
    summary.push('把本轮要求追加到主智能体描述');
  }
  summary.push(...strategy);
  const ask = (patch.systemPrompt?.length ?? 0) > 32000 || session.mode === 'step' || (session.mode === 'smart' && sensitive);
  const turn: Turn = { input: input.trim(), goal: first ? text : undefined, summary, state: ask ? 'pending' : 'applied' };
  return {
    ...session, turns: [...session.turns, turn],
    draft: ask ? session.draft : { ...session.draft, ...patch },
    pending: ask ? patch : undefined, undo: ask || first ? undefined : session.draft,
  };
}
export function startSession(mode: Mode, input: string, resources?: RuntimeResource[]) {
  return propose({ id: clientUuid(), revision: 1, mode, builderDeploymentId: '0', draft: emptyDraft(), turns: [] }, input, resources);
}
export function resolveTurn(s: Session, state: 'applied' | 'rejected' | 'undone'): Session {
  if (state === 'undone' ? !s.undo : !s.pending) return s;
  return {
    ...s, pending: undefined, undo: state === 'applied' && s.turns.length > 1 ? s.draft : undefined,
    draft: state === 'undone' ? s.undo! : state === 'applied' ? { ...s.draft, ...s.pending } : s.draft,
    turns: s.turns.map((t,i) => i === s.turns.length - 1 ? { ...t, state } : t),
  };
}

