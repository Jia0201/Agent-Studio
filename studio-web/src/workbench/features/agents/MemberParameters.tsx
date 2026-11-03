import { useQuery } from '@tanstack/react-query';
import { api, errorText, type ParameterSettingsView } from '../../api';
import { ParameterControls } from '../../ParameterControls';
import type { AgentDraftMember } from './types';

export function MemberParameters({ hideSave=false, member, change, onSave, saving }: { hideSave?:boolean; member: AgentDraftMember; change: (patch: Partial<AgentDraftMember>) => void; onSave: () => void; saving: boolean }) {
  const query = useQuery({ queryKey: ['agent-member-parameters', member.deploymentId], queryFn: () => api<ParameterSettingsView>(`/deployments/${member.deploymentId}/parameter-settings?operation=chat`), enabled: !!member.deploymentId });
  if (!member.deploymentId) return <p className="as-inline-note">选择模型后读取该模型的参数定义。</p>;
  if (query.isPending) return <p role="status">正在加载参数定义…</p>;
  if (query.isError) return <div role="alert">{errorText(query.error)} <button type="button" className="as-button" onClick={() => void query.refetch()}>重新加载</button></div>;
  const definitions = query.data.definitions.filter(item => item.key !== 'system' && item.key !== 'tools');
  const incompatible = Object.keys(member.parameterSettings ?? {}).filter(key => !definitions.some(item => item.key === key));
  return <><ParameterControls showSave={!hideSave} definitions={definitions} personal={query.data.personalDefaults} value={member.parameterSettings ?? {}} change={parameterSettings => change({ parameterSettings })} onSave={onSave} busy={saving} saveLabel="保存配置" defaultMode="custom"/>{incompatible.length > 0 && <div className="as-run-error" role="alert">当前模型不接受原参数：{incompatible.join('、')}。请恢复默认或切回原模型；不会静默丢弃。</div>}</>;
}
