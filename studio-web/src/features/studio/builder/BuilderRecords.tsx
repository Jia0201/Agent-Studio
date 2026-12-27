import { LoaderCircle } from 'lucide-react';
import { useEffect, useState } from 'react';
import { BuilderExecution } from '@/shared/ui/BuilderExecution';
import { isAgentStep, type BuilderRecord, type DraftProgress } from './replyStream';
import type { Turn } from './session';

const draftFields: Record<DraftProgress['field'], string> = {
  name: '智能体名称', systemPrompt: '主智能体描述', execution: '执行与协作配置',
  runtime: '底座配置', deploymentId: '模型配置', a2uiEnabled: '卡片设置', a2uiCardIds: '卡片配置',
  skillVersionIds: 'Skills 配置', mcpConnectionIds: 'MCP 配置', knowledgeBindings: '知识库配置',
};

export function draftPhase(progress?: DraftProgress, records: BuilderRecord[] = []) {
  if (!progress) return;
  if (records.at(-1)?.step === 'validated') return {title: '正在同步', label: '正在同步草稿'};
  if (records.some(record => record.step === 'reply')) return {title: '正在校验配置', label: '正在校验配置'};
  const count = progress.members ? ` · 已收到 ${progress.members} 个成员配置` : '';
  return {title: '正在生成配置', label: '正在生成' + draftFields[progress.field] + count};
}

export function DraftStatus({label}: {label: string}) {
  const [elapsed, setElapsed] = useState(0);
  useEffect(() => {
    const started = performance.now();
    const timer = window.setInterval(() => setElapsed(Math.floor((performance.now() - started) / 1000)), 1000);
    return () => window.clearInterval(timer);
  }, []);
  return <div className="ab-draft-status">
    <LoaderCircle aria-hidden="true"/>
    <span role="status">{label}</span>
    {elapsed >= 5 && <span role="timer">{elapsed} 秒</span>}
  </div>;
}

export function BuilderRecords({ records = [], turn, replying = false, recovering, drafting }: {
  records?: BuilderRecord[]; turn?: Turn; replying?: boolean; recovering?: boolean; drafting?: boolean;
}) {
  const steps = Array.isArray(turn?.agentSteps) ? turn.agentSteps : records;
  const replies = records.filter(record => record.step === 'reply');
  return <BuilderExecution records={replies} steps={steps.filter(isAgentStep)}
    replying={replying} finished={!!turn || !!drafting} recovering={recovering}/>;
}
