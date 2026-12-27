import { useQuery } from '@tanstack/react-query';
import { FileCode2, Plug, Wrench } from 'lucide-react';
import { api } from '@/shared/api/client';
import { StudioQueryError } from '@/shared/ui/QueryFeedback';
import { BindingPicker } from '@/shared/ui/BindingPicker';
import { AgentDataState, AgentSkeleton } from './AgentState';

export type RuntimeResource = {
  id: string;
  name: string;
  type: 'skill' | 'memory' | 'mcp' | 'tool';
  currentRevision: number;
  versionId: string;
  manifest?: { functionName?: string };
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
      detail: (type === 'tool' && item.manifest?.functionName ? item.manifest.functionName + ' · ' : '') + '版本 ' + item.currentRevision,
      checked,
      disabled: locked || (!checked && selected.length >= limit),
      toggle: () => onChange(checked ? selected.filter(id => id !== key) : [...selected, key]),
    };
  });
  const state = resources.isPending ? <AgentSkeleton rows={3}/> : resources.isError ?
    <StudioQueryError error={resources.error} label="重新读取" retry={() => resources.refetch()} /> : null;
  const missing = selected.filter(id => !choices.some(item => item.key === id));
  const warning = resources.isSuccess && missing.length > 0 && (
    <div role="alert" className={editor ? 'binding-picker__warning' : 'as-inline-note'}>
      有 {missing.length} 项已保存引用不在当前可用列表中，尚未移除。
      <button type="button" className="as-button" disabled={locked || resources.isFetching}
        onClick={() => onChange(selected.filter(id => !missing.includes(id)))}>移除不可用引用</button>
    </div>
  );
  if (editor && type !== 'memory') {
    return <BindingPicker key={type} title={type === 'skill' ? 'Skills' : type === 'tool' ? '工具' : 'MCP 工具'}
      icon={type === 'skill' ? <FileCode2 aria-hidden="true"/> : type === 'tool' ? <Wrench aria-hidden="true"/> : <Plug aria-hidden="true"/>}
      choices={choices} limit={limit} selectedCount={selected.length} state={state}>
      {type === 'tool' && resources.isSuccess && !items.length && (
        <p className="as-muted">先在「资源 → 工具」发布工具，再回来选择版本。</p>
      )}
      {type === 'tool' && resources.isSuccess && missing.length ? (
        <div className="binding-picker__warning">
          以下绑定不在最新发布列表中。可保留原版本，或移除后选择新版。
          {missing.map(id => <button key={id} type="button" className="as-button" title={id}
            disabled={locked || resources.isFetching} onClick={() => onChange(selected.filter(key => key !== id))}>
            移除版本 {id.slice(0, 8)}
          </button>)}
        </div>
      ) : warning}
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
