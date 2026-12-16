import { ArrowLeft } from 'lucide-react';
import type { ReactNode } from 'react';
import { AgentWorkspaceShell } from '@/shared/ui/AgentWorkspaceShell';
import type { AgentView, FeatureAction } from './types';
import './styles/agents.css';

const viewLabels: Record<AgentView, string> = {
  applications: 'Agent 应用',
  create: '创建应用',
  external: '接入外部 Agent',
  preview: '预览',
  orchestration: '编排',
  member: '成员配置',
  conversation: '对话调试',
  'mobile-preview': '手机预览',
  trace: '运行记录',
  context: '上下文检查',
  memory: '记忆',
  skills: 'Skills',
  mcp: 'MCP 与工具',
  tests: '测试对比',
  releases: '版本',
  settings: '项目设置',
};

export function AgentStudioFeature({ view, applicationName, actions, inspector, onNavigate, onBack, inspection=false, experience=false, children }: {
  view: AgentView;
  applicationName?: string | null;
  actions?: FeatureAction[];
  inspector?: ReactNode;
  onNavigate?: (view: AgentView) => void;
  onBack?: () => void;
  inspection?: boolean;
  experience?: boolean;
  children: ReactNode;
}) {
  const insideApplication = ['preview', 'orchestration', 'member', 'conversation', 'mobile-preview', 'trace', 'context', 'tests', 'releases'].includes(view);
  const activeSection = view === 'member' ? 'orchestration' : view === 'mobile-preview' ? 'conversation' : view === 'context'&&!inspection&&!experience ? 'trace' : view;
  const backLabel=inspection?'返回观测中心':experience?'返回 Agent 广场':'返回应用';
  return <AgentWorkspaceShell
    leading={insideApplication&&onBack?<button type="button" className="as-button" aria-label={backLabel} onClick={onBack}><ArrowLeft/>{inspection||experience?backLabel:'返回'}</button>:undefined}
    title={insideApplication && applicationName ? applicationName : viewLabels[view]}
    eyebrow={undefined}
    sections={undefined}
    activeSection={activeSection}
    onSectionChange={id => onNavigate?.(id as AgentView)}
    actions={actions}
    inspector={inspector}
  >{children}</AgentWorkspaceShell>;
}
