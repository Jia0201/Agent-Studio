import { CircleAlert, FlaskConical, Rocket, Settings2 } from 'lucide-react';
import type { AgentReleaseSummary, AgentTestSummary, DataState } from '@/features/agents/types';
import { AgentDataState, AgentSkeleton } from './AgentState';

export function AgentLifecycleWorkspace({ mode, state, tests = [], releases = [], settings }: {
  mode: 'tests' | 'releases' | 'settings';
  state: DataState;
  tests?: AgentTestSummary[];
  releases?: AgentReleaseSummary[];
  settings?: React.ReactNode;
}) {
  if (state === 'loading') return <AgentSkeleton rows={6}/>;
  if (state === 'error') return <AgentDataState state="error" title="数据加载失败" description="服务端结果不可用，当前页面不会填充占位记录。"/>;
  if (mode === 'settings') return <section className="as-settings">{settings ?? <AgentDataState state="unavailable" title="设置接口尚未接入" description="记忆持久化已确定使用 MySQL 与 MinIO；参数与保留策略等待真实接口。"/>}</section>;
  const items = mode === 'tests' ? tests : releases;
  if (state === 'empty' || items.length === 0) return <AgentDataState state="empty" title={mode === 'tests' ? '暂无测试报告' : '暂无发布版本'} description={mode === 'tests' ? '测试必须固定候选版本、基线版本和用例版本。' : '发布版本固定应用版本、资源引用与 Runtime 镜像。'}/>;
  return <section className="as-lifecycle"><header>{mode === 'tests' ? <FlaskConical aria-hidden="true"/> : <Rocket aria-hidden="true"/>}<strong>{mode === 'tests' ? '测试与版本对比' : '版本与部署'}</strong></header><div className="as-table-scroll"><table><thead><tr>{mode === 'tests' ? <><th>测试集</th><th>候选</th><th>基线</th><th>状态</th><th>更新时间</th></> : <><th>版本</th><th>应用版本</th><th>状态</th><th>创建时间</th></>}</tr></thead><tbody>{mode === 'tests' ? tests.map(test => <tr key={test.id}><td>{test.name}</td><td>{test.candidateVersion}</td><td>{test.baselineVersion || '未提供'}</td><td><LifecycleStatus value={test.status}/></td><td>{test.updatedAt}</td></tr>) : releases.map(release => <tr key={release.id}><td>{release.version}</td><td><code>{release.applicationVersionId}</code></td><td><LifecycleStatus value={release.status}/></td><td>{release.createdAt}</td></tr>)}</tbody></table></div></section>;
}

function LifecycleStatus({ value }: { value: AgentTestSummary['status'] | AgentReleaseSummary['status'] }) {
  const danger = value === 'failed';
  return <span className={`as-lifecycle-status${danger ? ' is-danger' : ''}`}>{danger ? <CircleAlert aria-hidden="true"/> : value === 'blocked' ? <Settings2 aria-hidden="true"/> : null}{value}</span>;
}
