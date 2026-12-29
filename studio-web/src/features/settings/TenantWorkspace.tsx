import { useRef, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { Building2, Pencil, Plus, Search, Users, X } from 'lucide-react';
import { Button, Dialog, DialogContent, DialogDescription, DialogTitle, ErrorMessage, Field, Input, Select, StudioQueryError } from '@/shared/ui';
import type { TenantMemberView, TenantWorkspaceView } from '@agent-studio/contracts/legacy/tenants';
import { api, errorText } from '@/shared/api/client';
import { clientUuid } from '@/shared/lib/uuid';
import type { StudioContexts } from '@/features/studio/contracts';
import {useEditorGuard} from '@/features/studio/useNavigationGuard';

type Editor = { kind: 'tenant' | 'space' | 'rename' | 'member'; member?: TenantMemberView; space?: TenantWorkspaceView };
export function TenantWorkspace() {
  const client = useQueryClient();
  const contexts = useQuery({ queryKey: ['studio-contexts'], queryFn: () => api<StudioContexts>('/me/contexts') });
  const [selected, setSelected] = useState(''), [query, setQuery] = useState('');
  const [tab, setTab] = useState<'spaces' | 'members'>('spaces');
  const [workspace, setWorkspace] = useState<TenantWorkspaceView | null>(null);
  const tenants = [...new Map((contexts.data?.items ?? []).filter(item => item.tenantId).map(item => [item.tenantId!, { id: item.tenantId!, name: item.tenantName!, admin: item.tenantRole === 'admin' }])).values()];
  const currentTenant = contexts.data?.items.find(item => item.workspaceId === contexts.data.currentWorkspaceId)?.tenantId;
  const tenantId = tenants.some(item => item.id === selected) ? selected : currentTenant ?? tenants[0]?.id;
  const tenantAdmin = tenants.some(item => item.id === tenantId && item.admin);
  const canManageMembers = workspace ? workspace.canManageMembers === true || tenantAdmin : tenantAdmin;
  const spaces = useQuery({ queryKey: ['tenant-workspaces', tenantId], queryFn: () => api<{ items: TenantWorkspaceView[] }>(`/tenants/${tenantId}/workspaces`), enabled: Boolean(tenantId) });
  const members = useQuery({ queryKey: ['tenant-members', tenantId, workspace?.id ?? null], queryFn: () => api<{ items: TenantMemberView[] }>(`/tenants/${tenantId}${workspace ? `/workspaces/${workspace.id}` : ''}/members`), enabled: Boolean(tenantId) && tab === 'members' && canManageMembers });
  const [editor, setEditor] = useState<Editor | null>(null), [name, setName] = useState(''), [userId, setUserId] = useState('');
  const [phone, setPhone] = useState(''), [memberSearch, setMemberSearch] = useState('');
  const [role, setRole] = useState('member'), [enabled, setEnabled] = useState(true), [busy, setBusy] = useState(false), [error, setError] = useState('');
  const keys = useRef(new Map<string, string>()),initial=useRef(''),requestLock=useRef(false);
  const {requestLeave,guard}=useEditorGuard(Boolean(editor)&&JSON.stringify({name,userId,phone,role,enabled})!==initial.current);
  const candidates = useQuery({ queryKey: ['tenant-workspace-candidates', tenantId, workspace?.id], queryFn: () => api<{ items: TenantMemberView[] }>(`/tenants/${tenantId}/workspaces/${workspace!.id}/candidates`), enabled: editor?.kind === 'member' && !editor.member && Boolean(workspace) && canManageMembers });
  const open = (next: Editor) => {
    initial.current=JSON.stringify({name:next.space?.name??'',userId:next.member?.userId??'',phone:'',role:next.member?.role??'member',enabled:next.member?.enabled??true});
    setError(''); setName(next.space?.name ?? ''); setUserId(next.member?.userId ?? ''); setPhone(''); setMemberSearch('');
    setRole(next.member?.role ?? 'member'); setEnabled(next.member?.enabled ?? true); setEditor(next);
  };
  const close = () => { if (!busy) requestLeave(()=>setEditor(null)); };
  const submit = async () => {
    if (!editor || busy || requestLock.current) return;
    let path = `/tenants/${tenantId}`, method = 'POST', payload: Record<string, unknown>;
    if (editor.kind === 'tenant') { path = '/platform/tenants'; payload = { name, adminUserId: userId }; }
    else if (editor.kind === 'space') { path += '/workspaces'; payload = { name }; }
    else if (editor.kind === 'rename') { path += `/workspaces/${editor.space!.id}`; method = 'PATCH'; payload = { name }; }
    else if (workspace || editor.member) { path += `${workspace ? `/workspaces/${workspace.id}` : ''}/members/${encodeURIComponent(userId)}`; method = 'PUT'; payload = { role, enabled }; }
    else { path += '/members'; payload = { phone, role }; }
    const body = JSON.stringify(payload), identity = `${method}:${path}:${body}`;
    if (!keys.current.has(identity)) keys.current.set(identity, clientUuid());
    requestLock.current=true;setBusy(true); setError('');
    try {
      await api(path, { method, headers: { 'Idempotency-Key': keys.current.get(identity)! }, body });
      keys.current.delete(identity);
      await Promise.all(['studio-contexts', 'platform-tenants', 'tenant-workspaces', 'tenant-members', 'tenant-workspace-candidates', 'actor'].map(key => client.invalidateQueries({ queryKey: [key] })));
      setEditor(null);
    } catch (cause) { setError(errorText(cause)); } finally { requestLock.current=false;setBusy(false); }
  };
  const visibleSpaces = (spaces.data?.items ?? []).filter(item => item.name.toLowerCase().includes(query.toLowerCase()));
  const choices = (candidates.data?.items ?? []).filter(item => `${item.displayName ?? ''} ${item.phone}`.toLowerCase().includes(memberSearch.toLowerCase()));
  const visibleMembers = (members.data?.items ?? []).filter(item => `${item.displayName ?? ''} ${item.phone}`.toLowerCase().includes(query.toLowerCase()));
  const title = editor?.kind === 'tenant' ? '开通租户' : editor?.kind === 'space' ? '创建项目空间' : editor?.kind === 'rename' ? '修改空间名称' : editor?.member ? '成员与角色' : workspace ? '邀请空间成员' : '添加租户成员';
  const memberInvalid = editor?.kind === 'member' && !editor.member && (workspace ? !userId : !phone.trim());
  const description = editor?.kind === 'tenant' ? '新租户不会复制个人凭据。'
    : editor?.kind === 'space' ? '创建后，你可以邀请成员并分配空间角色。'
    : editor?.kind === 'rename' ? '修改名称不会改变空间成员和权限。'
    : editor?.member ? (workspace ? '仅修改当前空间的成员权限。' : '修改该成员在当前租户的权限。')
    : workspace ? '选择当前租户的成员，加入空间后保留原租户权限。'
    : '请填写已开通账号的手机号，成员启用后将加入默认空间。';
  return <section className="studio-directory">
    <div className="studio-content-toolbar">
      <label className="studio-search-field"><Search/><Input aria-label={tab === 'spaces' ? '搜索项目空间' : '搜索成员'} value={query} onChange={event => setQuery(event.target.value)} placeholder={tab === 'spaces' ? '搜索项目空间…' : '搜索姓名或手机号…'}/></label>
      <Select aria-label="选择租户" value={tenantId ?? ''} disabled={!contexts.isSuccess || !tenants.length}
        onValueChange={value => { setSelected(value); setWorkspace(null); setTab('spaces'); setQuery(''); }}>
        {!tenants.length && <option value="">{contexts.isSuccess ? '租户归属待配置' : '选择租户'}</option>}
        {tenants.map(item => <option value={item.id} key={item.id}>{item.name}</option>)}
      </Select>
      {tenantAdmin && <div className="studio-tab-group" role="group" aria-label="租户管理内容">
        <Button variant="ghost" aria-pressed={tab === 'spaces'} onClick={() => { setTab('spaces'); setWorkspace(null); setQuery(''); }}>项目空间</Button>
        <Button variant="ghost" aria-pressed={tab === 'members' && !workspace} onClick={() => { setTab('members'); setWorkspace(null); setQuery(''); }}>租户成员</Button>
      </div>}
      <span className="studio-toolbar-spacer"/>
      {contexts.data?.platformAdmin && <Button onClick={() => open({ kind: 'tenant' })}>开通租户</Button>}
      {tenantId && (tab === 'spaces' || canManageMembers) && <Button variant="default" onClick={() => open({ kind: tab === 'spaces' ? 'space' : 'member' })}><Plus/>{tab === 'spaces' ? '创建空间' : workspace ? '邀请成员' : '添加成员'}</Button>}
    </div>
    <div className="studio-directory-scroll">
      {contexts.isPending ? <div className="studio-loading" role="status">正在读取租户与空间权限…</div> : contexts.isError ? <StudioQueryError error={contexts.error} retry={() => contexts.refetch()}/> : !tenantId ? <div className="studio-empty-inline">当前空间尚未完成租户归属迁移，请由管理员运行默认租户迁移。原数据不会自动删除。</div> : tab === 'spaces' ? <>
        {spaces.isPending ? <div className="studio-loading" role="status">正在读取空间…</div> : spaces.isError ? <StudioQueryError error={spaces.error} retry={() => spaces.refetch()}/> : <div className="studio-table-scroll"><table className="studio-table">
          <thead><tr><th>项目空间</th><th>成员</th><th>当前角色</th><th>归属租户</th><th>操作</th></tr></thead>
          <tbody>{visibleSpaces.map(item => {
            const mine = contexts.data?.items.find(context => context.workspaceId === item.id);
            const manage = item.canManageMembers === true || tenantAdmin;
            const ownRole = item.currentRole ?? mine?.workspaceRole;
            return <tr key={item.id}><td><span className="studio-cell-label"><Building2/>{item.name}{item.isDefault && <small className="studio-status-pill">默认</small>}{item.id === contexts.data?.currentWorkspaceId && <small className="studio-status-pill studio-status-pill--current">当前</small>}</span></td><td>{item.memberCount ?? '—'}</td><td>{ownRole === 'admin' ? '空间管理员' : ownRole === 'member' ? '空间成员' : '未加入'}</td><td>{tenants.find(tenant => tenant.id === item.tenantId)?.name}</td><td><div className="tenant-row-actions">{manage ? <><Button onClick={() => { setWorkspace(item); setTab('members'); setQuery(''); }}><Users/>成员与角色</Button><Button variant="ghost" aria-label={`修改空间名称：${item.name}`} onClick={() => open({ kind: 'rename', space: item })}><Pencil/></Button></> : <span className="studio-muted">由空间管理员管理成员</span>}</div></td></tr>;
          })}</tbody>
        </table>{!visibleSpaces.length && <div className="studio-empty-inline">{query ? '没有符合条件的项目空间' : '暂无项目空间'}</div>}</div>}
        {spaces.isSuccess && <p className="studio-muted tenant-permission-note">空间成员只能访问获准资源。个人模型连接、凭据和历史记录不会自动共享。</p>}
      </> : <>
        {workspace && <div className="studio-content-toolbar">
          <strong>{workspace.name} · 空间成员</strong>
          <Button variant="ghost" onClick={() => { setWorkspace(null); setTab('spaces'); setQuery(''); }}>返回空间列表</Button>
        </div>}
        {members.isPending ? <div className="studio-loading" role="status">正在读取成员…</div> : members.isError ? <StudioQueryError error={members.error} retry={() => members.refetch()}/> : <div className="studio-table-scroll"><table className="studio-table"><thead><tr><th>成员</th><th>手机号</th><th>角色</th><th>状态</th><th>操作</th></tr></thead><tbody>{visibleMembers.map(item => <tr key={item.userId}><td>{item.displayName || `用户 ${item.phone.slice(-4)}`}</td><td>{item.phone}</td><td>{item.role === 'admin' ? workspace ? '空间管理员' : '租户管理员' : '成员'}</td><td>{item.enabled ? '已启用' : '已停用'}</td><td><Button onClick={() => open({ kind: 'member', member: item })}>编辑权限</Button></td></tr>)}</tbody></table>{!visibleMembers.length && <div className="studio-empty-inline">暂无符合条件的成员</div>}</div>}
      </>}
    </div>
    <Dialog open={Boolean(editor)} onOpenChange={value => { if (!value) close(); }}><DialogContent className="tenant-editor-dialog">
      <header className="studio-dialog-heading"><DialogTitle>{title}</DialogTitle><Button variant="ghost" size="icon" aria-label="关闭租户管理弹窗" disabled={busy} onClick={close}><X/></Button></header>
      <form onSubmit={event => { event.preventDefault(); void submit(); }}>
        <div className="tenant-editor-body">
          <DialogDescription className="tenant-editor-description">{description}</DialogDescription>
          <fieldset className="interaction-fieldset" disabled={busy}>
            {editor?.kind !== 'member' && <Field label={editor?.kind === 'tenant' ? '租户名称' : '空间名称'}><Input aria-label={editor?.kind === 'tenant' ? '租户名称' : '空间名称'} value={name} required maxLength={editor?.kind === 'tenant' ? 120 : 80} onChange={event => setName(event.target.value)}/></Field>}
            {editor?.kind === 'tenant' && <Field label="管理员账户 ID"><Input aria-label="管理员账户 ID" value={userId} required onChange={event => setUserId(event.target.value.trim())}/></Field>}
            {editor?.kind === 'member' && <>
              {editor.member ? <Field label="成员账号"><Input aria-label="成员账号" value={`${editor.member.displayName || '用户'} · ${editor.member.phone}`} readOnly/></Field> : workspace ? <>
                <Field label="搜索租户成员"><Input aria-label="搜索可邀请成员" placeholder="姓名或手机号" value={memberSearch} onChange={event => setMemberSearch(event.target.value)}/></Field>
                {candidates.isError ? <StudioQueryError error={candidates.error} retry={() => candidates.refetch()}/> : <Field label="选择成员"><Select aria-label="选择空间成员" value={userId} onValueChange={setUserId} disabled={candidates.isPending}><option value="">{candidates.isPending ? '正在读取…' : '选择本租户成员'}</option>{choices.map(item => <option key={item.userId} value={item.userId}>{`${item.displayName || '用户'} · ${item.phone}${members.data?.items.some(member => member.userId === item.userId) ? '（已加入）' : ''}`}</option>)}</Select></Field>}
                {candidates.isSuccess && !choices.length && <p className="studio-muted">没有匹配的租户成员，请联系租户管理员先添加账号。</p>}
              </> : <Field label="成员手机号"><Input aria-label="成员手机号" type="tel" autoComplete="off" required value={phone} onChange={event => setPhone(event.target.value)}/></Field>}
              <Field label="成员角色"><Select aria-label="成员角色" value={role} onValueChange={setRole}><option value="member">成员</option><option value="admin">{workspace ? '空间管理员' : '租户管理员'}</option></Select></Field>
              {editor.member && <label className="studio-checkbox"><input type="checkbox" checked={enabled} onChange={event => setEnabled(event.target.checked)}/>启用成员权限</label>}
              {!enabled && <p role="alert">保存后将撤销此范围的访问权限及登录会话，不会删除历史数据。</p>}
            </>}
            <ErrorMessage message={error}/>
          </fieldset>
        </div>
        <footer className="dialog-actions"><Button disabled={busy} onClick={close}>取消</Button><Button loading={busy} loadingLabel="保存中…" variant="default" type="submit" disabled={busy || Boolean(memberInvalid)}>{busy ? '正在保存…' : '保存'}</Button></footer>
      </form>
    </DialogContent></Dialog>{guard}
  </section>;
}
