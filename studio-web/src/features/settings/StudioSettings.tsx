import { useEffect, useRef, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import {
  Box, Bot, Cable, Cpu, Gauge, KeyRound, Network, UserRound, Webhook,
} from 'lucide-react';
import { UserSettingsDialog } from '@/layout/UserMenu';
import { currentSearchParams } from '@/router';
import type { Actor } from '@/shared/api/client';
import { Button, ErrorMessage, StudioQueryError } from '@/shared/ui';
import { readAccess, readProfile } from './settingsAccount';
import { isForbidden } from './settingsApi';
import { AgentApiKeys } from './AgentApiKeys';
import { AgentGatewaySettings } from './AgentGatewaySettings';
import { BuiltinAgents } from './BuiltinAgents';
import { HooksSettings } from './HooksSettings';
import { ModelGatewaySettings } from './ModelGatewaySettings';
import { McpGatewaySettings } from './McpGatewaySettings';
import { RuntimeSettings } from './RuntimeSettings';
import { SandboxSettings } from './SandboxSettings';
import './studio-settings.css';

const account = [
  { id: 'profile', label: '基本设置', icon: UserRound },
  { id: 'api-keys', label: 'API Key 管理', icon: KeyRound },
];
const runtime = { id: 'runtime', label: '执行底座', icon: Cpu };
const admin = [
  { id: 'hooks', label: 'Hooks 钩子', icon: Webhook },
  { id: 'sandbox', label: 'Sandbox 沙箱', icon: Box },
  { id: 'mcp-gateway', label: 'MCP 网关', icon: Cable },
  { id: 'model-gateway', label: '模型网关', icon: Gauge },
  { id: 'agent-gateway', label: 'Agent 网关', icon: Network },
  { id: 'builtin-agents', label: '内置智能体', icon: Bot },
];

function AccountSettings({userId, workspaceId}: Pick<Actor, 'userId' | 'workspaceId'>) {
  const [dialog, setDialog] = useState<'profile' | 'security' | null>(null);
  const trigger = useRef<HTMLButtonElement | null>(null);
  const client = useQueryClient();
  const me = useQuery({
    queryKey: ['me', userId, workspaceId],
    queryFn: ({signal}) => readProfile(userId, workspaceId, signal),
    retry: false, gcTime: 0,
  });
  if (isForbidden(me.error)) return <ErrorMessage message="没有查看当前账号资料的权限。"/>;
  if (me.isError) return <StudioQueryError error={me.error} retry={() => me.refetch()}/>;
  if (!me.data) return <p role="status">正在读取个人资料…</p>;
  const user = me.data;
  return <section className="settings-account">
    <h2>个人资料</h2>
    <div className="settings-identity">
      <span className="profile-avatar">{user.avatar
        ? <img src={user.avatar.url} alt="用户头像"/>
        : (user.displayName || user.phone || '我').slice(0, 1)}</span>
      <strong>{user.displayName || '未设置名称'}</strong>
      <Button onClick={event => { trigger.current = event.currentTarget; setDialog('profile'); }}>编辑资料</Button>
    </div>
    <dl>
      <div><dt>手机号</dt><dd>{user.phone}</dd></div>
      <div><dt>工作空间</dt><dd>{user.workspace.name}</dd></div>
    </dl>
    <h2>账号安全</h2>
    <div className="settings-password">
      <div>登录密码<small>修改后，其他设备将退出登录。</small></div>
      <Button onClick={event => { trigger.current = event.currentTarget; setDialog('security'); }}>修改密码</Button>
    </div>
    {dialog && <UserSettingsDialog user={user} initialTab={dialog}
      onClose={() => { setDialog(null); requestAnimationFrame(() => trigger.current?.focus()); }}
      refresh={async () => { await client.invalidateQueries({queryKey: ['me']}); }}/>}
  </section>;
}

type SettingsProps = { selectedTab?: string; onSelectTab?: (tab: string) => void };

export function StudioSettings({selectedTab, onSelectTab}: SettingsProps = {}) {
  const [localTab, setLocalTab] = useState(() => currentSearchParams().get('tab'));
  const selected = selectedTab ?? localTab;
  const actor = useQueryClient().getQueryData<Actor>(['actor']);
  const authenticated = !!(actor?.userId && actor.workspaceId);
  const contexts = useQuery({
    queryKey: ['studio-contexts', actor?.userId, actor?.workspaceId],
    queryFn: ({signal}) => readAccess(signal),
    enabled: authenticated, retry: false, gcTime: 0,
  });
  const workspaceId = contexts.data?.currentWorkspaceId ?? actor?.workspaceId;
  const platformAdmin = contexts.isSuccess && contexts.data.platformAdmin === true;
  const execution = platformAdmin ? [runtime, ...admin] : [runtime];
  const tab = [...account, ...execution].find(item => item.id === selected)?.id ?? 'profile';
  const navigation = useRef<HTMLElement>(null);
  useEffect(() => {
    navigation.current?.querySelector('[aria-pressed=true]')?.scrollIntoView?.({block: 'nearest', inline: 'nearest'});
  }, [tab]);

  function group(name: string, items: typeof account) {
    return <div role="group" aria-label={name}>
      <span>{name}</span>
      {items.map(({id, label, icon: Icon}) =>
        <Button key={id} variant="ghost" aria-pressed={tab === id}
          onClick={() => {
            if (selected === id) return;
            const proceed = () => (onSelectTab ?? setLocalTab)(id);
            if ((tab === 'model-gateway' || tab === 'mcp-gateway') && !window.dispatchEvent(new CustomEvent('studio:before-navigate',
              { cancelable: true, detail: { proceed } }))) return;
            proceed();
          }}>
          <Icon aria-hidden="true"/>{label}
        </Button>)}
    </div>;
  }

  function content() {
    if (!authenticated || !actor || !workspaceId) return <ErrorMessage message="请登录后查看设置。"/>;
    if (admin.some(item => item.id === selected)) {
      if (isForbidden(contexts.error)) return <ErrorMessage message="没有查看当前空间管理设置的权限。"/>;
      if (contexts.isPending) return <p role="status">正在检查管理权限…</p>;
      if (contexts.isError) return <StudioQueryError error={contexts.error} retry={() => contexts.refetch()}/>;
    }
    switch (tab) {
      case 'api-keys': return <AgentApiKeys workspaceId={workspaceId}/>;
      case 'runtime': return <RuntimeSettings platformAdmin={platformAdmin} workspaceId={workspaceId}/>;
      case 'hooks': return <HooksSettings workspaceId={workspaceId}/>;
      case 'sandbox': return <SandboxSettings workspaceId={workspaceId}/>;
      case 'mcp-gateway': return <McpGatewaySettings workspaceId={workspaceId}/>;
      case 'model-gateway': return <ModelGatewaySettings userId={actor.userId} workspaceId={workspaceId}/>;
      case 'agent-gateway': return <AgentGatewaySettings workspaceId={workspaceId}/>;
      case 'builtin-agents': return <BuiltinAgents workspaceId={workspaceId}/>;
      default: return <AccountSettings userId={actor.userId} workspaceId={workspaceId}/>;
    }
  }
  return <section className="studio-settings">
    <nav aria-label="设置分类" ref={navigation}>
      {group('个人账户', account)}
      {group('运行管理', execution)}
    </nav>
    <div className="studio-settings-content" key={[tab, actor?.userId, workspaceId].join(':')}>
      {content()}
    </div>
  </section>;
}
