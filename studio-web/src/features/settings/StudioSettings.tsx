import { AgentApiKeys } from './AgentApiKeys';
import { RuntimeEngineSelector } from '@/features/agents/components/RuntimeEngineSelector';
import { useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { Button, Select } from '@/shared/ui';
import { api, downloadJson } from '@/shared/api/client';
import { UserSettingsDialog } from '@/layout/UserMenu';
import { BuiltinAgents } from './BuiltinAgents';
import { HooksSettings } from './HooksSettings';
import { SandboxSettings } from './SandboxSettings';
import { McpGatewaySettings } from './McpGatewaySettings';
import { AgentGatewaySettings } from './AgentGatewaySettings';
import type { StudioContexts, StudioMe } from '@/features/studio/contracts';
import { currentSearchParams } from '@/router';
import { StudioQueryError } from '@/shared/ui';

import {
  readAppearancePreferences,
  type AppearancePreferences,
} from './appearance';

export { readAppearancePreferences, type AppearancePreferences };
const adminTabs = [
  ['hooks', 'Hooks 钩子'], ['sandbox', 'Sandbox 沙箱'], ['mcp-gateway', 'MCP 网关'],
  ['agent-gateway', 'Agent 网关'], ['builtin-agents', '内置智能体'],
];
const isAdminTab = (tab: string) => adminTabs.some(([key]) => key === tab);

export function StudioSettings({preferences,onPreferences}:{preferences:AppearancePreferences;onPreferences:(preferences:AppearancePreferences)=>void}) {
  const initialTab = currentSearchParams().get('tab') ?? 'profile';
  const contexts = useQuery({queryKey:['studio-contexts'], queryFn:({signal})=>api<StudioContexts>('/me/contexts',{signal})});
  const platformAdmin = contexts.data?.platformAdmin === true && !contexts.isError;
  const [selected,setTab] = useState(isAdminTab(initialTab) || initialTab === 'api-keys' || initialTab === 'runtime' ? initialTab : 'profile');
  const [dialog,setDialog]=useState<'profile'|'security'|null>(null);
  const tab = !platformAdmin && isAdminTab(selected) ? 'profile' : selected;
  const me=useQuery({queryKey:['me'],queryFn:()=>api<StudioMe>('/me')});const client=useQueryClient();
  return <section className="studio-settings"><nav aria-label="设置分类">{[['profile','基本设置'],['runtime','执行底座'],...(platformAdmin ? adminTabs : []),['appearance','显示与动效'],['local','本地偏好'],['api-keys','API Key 管理']].map(([key,label])=><Button key={key} variant="ghost" aria-pressed={tab===key} onClick={()=>setTab(key)}>{label}</Button>)}</nav><div className="studio-settings-content">
    {tab==='hooks' ? <HooksSettings key={contexts.data?.currentWorkspaceId} workspaceId={contexts.data?.currentWorkspaceId}/> :
      tab==='sandbox' ? <SandboxSettings key={contexts.data?.currentWorkspaceId} workspaceId={contexts.data?.currentWorkspaceId}/> :
      tab==='mcp-gateway' ? <McpGatewaySettings key={contexts.data?.currentWorkspaceId} workspaceId={contexts.data?.currentWorkspaceId}/> :
      tab==='agent-gateway' ? <AgentGatewaySettings key={contexts.data?.currentWorkspaceId} workspaceId={contexts.data?.currentWorkspaceId}/> :
      tab==='builtin-agents'?<BuiltinAgents/>:tab==='profile'?<>{me.isPending?<p role="status">正在读取个人资料…</p>:me.isError?<StudioQueryError error={me.error} retry={()=>me.refetch()}/>:me.data&&<><h2>个人资料</h2><div className="studio-setting-row"><span>显示名称<strong>{me.data.displayName}</strong></span><Button onClick={()=>setDialog('profile')}>编辑资料</Button></div><div className="studio-setting-row"><span>手机号<strong>{me.data.phone}</strong></span><span className="studio-muted">只读</span></div><div className="studio-setting-row"><span>工作空间<strong>{me.data.workspace.name}</strong></span></div><h2>账号安全</h2><div className="studio-setting-row"><span>登录密码<small>修改后撤销其他设备会话</small></span><Button onClick={()=>setDialog('security')}>修改密码</Button></div></>}</>:tab==='runtime'?<><RuntimeEngineSelector/><p className="studio-muted">可在单个 Agent 配置或对话页更改新会话的默认底座。</p></>:tab==='appearance'?<><div className="studio-setting-row"><span>列表密度</span><Select aria-label="列表密度" value={preferences.density} onValueChange={value=>onPreferences({...preferences,density:value==='compact'?'compact':'comfortable'})}><option value="comfortable">舒适</option><option value="compact">紧凑</option></Select></div><label className="studio-setting-row"><span>启用界面动效<small>系统减少动态效果设置始终优先</small></span><input type="checkbox" checked={preferences.motion} onChange={event=>onPreferences({...preferences,motion:event.target.checked})}/></label></>:tab==='api-keys'?<AgentApiKeys/>:<><p className="studio-muted">仅导出本浏览器的列表密度和动效设置，不含应用、密钥或对话。</p><div className="studio-setting-row"><span>导出界面偏好</span><Button onClick={()=>downloadJson('studio-appearance.json',{schemaVersion:1,preferences})}>导出 JSON</Button></div><div className="studio-setting-row"><span>恢复界面默认值<small>不会删除服务端数据</small></span><Button onClick={()=>onPreferences({density:'comfortable',motion:true})}>恢复默认</Button></div></>}</div>{me.data&&dialog&&<UserSettingsDialog user={me.data} initialTab={dialog} onClose={()=>setDialog(null)} refresh={async()=>{await client.invalidateQueries({queryKey:['me']});}}/>}</section>;
}
