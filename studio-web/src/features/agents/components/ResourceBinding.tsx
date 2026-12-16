import { useQuery } from '@tanstack/react-query';
import { FileCode2, Plug } from 'lucide-react';
import { api, errorText } from '@/shared/api/client';
import { BindingPicker } from '@/shared/ui/BindingPicker';
import { AgentDataState, AgentSkeleton } from './AgentState';

export type RuntimeResource = {
  id: string;
  name: string;
  type: 'skill' | 'memory' | 'mcp';
  currentRevision: number;
  versionId: string;
};

export function useAgentResources() {
  return useQuery({
    queryKey: ['agent-resources'],
    queryFn: async ({signal}) => (await api<{items: RuntimeResource[]}>('/agent-resources', {signal})).items,
    retry: false,
  });
}

type Props = {
  type: RuntimeResource['type'];
  selected: string[];
  onChange: (ids: string[]) => void;
  onManage?: () => void;
  editor?: boolean;
  locked?: boolean;
};

export function ResourceBinding(props: Props) {
  const resources = useAgentResources();
  return <ResourceBindingPanel {...props} resources={resources}/>;
}

export function ResourceBindingPanel({
  resources, type, selected, onChange, onManage, editor, locked = false,
}: Props & { resources: ReturnType<typeof useAgentResources> }) {
  const items = resources.data?.filter(item => item.type === type) ?? [];
  const limit = type === 'memory' ? 8 : 32;
  const choices = items.map(item => {
    const key = type === 'memory' ? item.id : item.versionId;
    const checked = selected.includes(key);
    return {
      key,
      name: item.name,
      detail: '版本 ' + item.currentRevision,
      checked,
      disabled: locked || (!checked && selected.length >= limit),
      toggle: () => onChange(checked ? selected.filter(id => id !== key) : [...selected, key]),
    };
  });
  const state = resources.isPending ? <AgentSkeleton rows={3}/> : resources.isError ?
    <AgentDataState state="error" title="资源读取失败" description={errorText(resources.error)}
      action={{label: '重新读取', onClick: () => void resources.refetch()}}/> : null;
  const missing = selected.filter(id => !choices.some(item => item.key === id));
  const warning = resources.isSuccess && missing.length > 0 && (
    <div role="alert" className={editor ? 'binding-picker__warning' : 'as-inline-note'}>
      有 {missing.length} 项已保存引用不在当前可用列表中，尚未移除。
      <button type="button" className="as-button" disabled={locked || resources.isFetching}
        onClick={() => onChange(selected.filter(id => !missing.includes(id)))}>移除不可用引用</button>
    </div>
  );
  if (editor && type !== 'memory') {
    return <BindingPicker key={type} title={type === 'skill' ? 'Skills' : 'MCP 工具'}
      icon={type === 'skill' ? <FileCode2 aria-hidden="true"/> : <Plug aria-hidden="true"/>}
      choices={choices} limit={limit} selectedCount={selected.length} state={state}>
      {warning}
    </BindingPicker>;
  }
  return <>
    <div className="as-purpose">
      <strong>{onManage ? '已绑定' : '已选择'} {selected.length} 项</strong>
      {onManage && <button className="as-button" type="button" onClick={onManage}>管理资源</button>}
    </div>
    {state ?? (!choices.length
      ? <AgentDataState state="empty" title="暂无可绑定资源" description="创建自己的资源后，再返回成员配置绑定。"/>
      : <div className="as-resource-bindings">
          {choices.map(item => <label key={item.key}>
            <input type="checkbox" checked={item.checked} disabled={item.disabled} onChange={item.toggle}/>
            <span><strong>{item.name}</strong><small>{item.detail}</small></span>
          </label>)}
        </div>)}
    {warning}
  </>;
}
