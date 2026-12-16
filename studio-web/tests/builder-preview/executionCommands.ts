import { initialExecution, type ExecutionDraft } from '@/features/agents/creation/execution';

// Only consume complete setting commands. Mentions inside goals or resource names stay intact.
function setting(input: string): Partial<ExecutionDraft> | undefined {
  const value = input.toLowerCase().replace(/\s+/g, '')
    .replace(/^(?:请|帮我)?(?:使用|采用|选择|改为|改成|切换到|切换为|切换成|设置为)?/, '')
    .replace(/模式$/, '');
  const enabled = !/^(?:关闭|禁用|取消)/.test(value);
  const key = value.replace(/^(?:开启|启用|打开|关闭|禁用|取消)/, '');
  if (/^(动态调整计划|动态调整|动态重规划|重新规划|replan)$/.test(key)) {
    return enabled ? { mode: 'plan', replan: true } : { replan: false };
  }
  if (key === '共享进度' || key === '共享任务进度') return { shareProgress: enabled };
  if (/^(互审|成员互审|交叉审核)$/.test(key)) return { review: enabled };
  if (/^(计划执行|先计划再执行|先规划再执行|plan)$/.test(key)) {
    return enabled ? { mode: 'plan' } : { mode: 'react', replan: false };
  }
  if (/^(团队协作|ai-?teams)$/.test(key)) return { collaboration: enabled ? 'teams' : 'single' };
  if (key === '主从协作') return { collaboration: enabled ? 'supervisor' : 'single' };
  if (!enabled) return;
  if (/^(自主执行|react)$/.test(key)) return { mode: 'react', replan: false };
  if (key === '单智能体') return { collaboration: 'single' };
}

export function executionRequest(input: string, current?: ExecutionDraft) {
  let execution: ExecutionDraft | undefined;
  const remaining: string[] = [];
  for (const clause of input.split(/[，,。；;、\n]/)) {
    const settings = clause.split(/和|并且?|[+＋]/).map(setting);
    if (settings.some(item => !item)) {
      if (clause.trim()) remaining.push(clause.trim());
    } else {
      execution = Object.assign({}, execution ?? current ?? initialExecution(), ...settings);
    }
  }
  const summary: string[] = [];
  if (!execution) return { text: input, summary, execution };
  if (execution.mode !== current?.mode || execution.replan !== current?.replan) {
    summary.push(execution.mode === 'react' ? '自主执行' : '计划执行' + (execution.replan ? '，动态调整计划' : ''));
  }
  if (execution.collaboration !== current?.collaboration) {
    summary.push(({ single:'单智能体', supervisor:'主从协作', teams:'AI Teams' })[execution.collaboration]);
  }
  if (execution.collaboration === 'teams') {
    if (execution.shareProgress !== current?.shareProgress) summary.push(execution.shareProgress ? '共享进度' : '关闭共享进度');
    if (execution.review !== current?.review) summary.push(execution.review ? '成员互审' : '关闭成员互审');
  }
  if (!summary.length) summary.push('保留当前执行设置');
  return { text: remaining.join('，'), execution, summary };
}
