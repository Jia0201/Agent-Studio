import { useEffect, useRef, useState } from 'react';
import { KeyRound, Pencil, Plus, Search, Trash2 } from 'lucide-react';
import { isForbidden } from './settingsApi';
import { useAgentKeys } from './useAgentKeys';
import { Button, ErrorMessage, Input, Select, StudioQueryError } from '@/shared/ui';
import { DirectoryPagination } from '@/shared/ui/DirectoryPagination';
import { KeyEditorDialog, EditKeyRateDialog } from './KeyDialogs';
import { KeyConfirmationDialog, KeyDetailsDialog } from './KeyRecordDialog';
import { canEditKey, defaultKeyRate, keyAgents, keyDate, keyStatus, type KeyFilter, type KeyView } from './agentKeys';
import './agent-keys.css';

const statusStyle = {'有效': 'studio-status--succeeded', '已过期': 'studio-status--unknown', '已撤销': ''};

export function AgentApiKeys({workspaceId}: {workspaceId?: string}) {
  const {keys, options, busy, refresh, accept, directory, picker} = useAgentKeys(workspaceId);
  const [dialog, setDialog] = useState<'create' | {kind: 'details' | 'edit' | 'rate' | 'revoke' | 'delete'; item: KeyView} | null>(null);
  const {query, search, setSearch, searching, setFilter, pagination} = directory;
  const {page, pageSize, status, search: keyword} = query;
  const [now, setNow] = useState(Date.now);
  const [notice, setNotice] = useState('');
  const trigger = useRef<HTMLButtonElement | null>(null);
  const table = useRef<HTMLDivElement>(null);
  const rows = keys.isSuccess ? keys.data.items : [];
  const agents = options.isSuccess ? options.data.items : [];
  useEffect(() => {
    const timeout = window.setInterval(() => setNow(Date.now()), 30_000);
    return () => window.clearInterval(timeout);
  }, []);
  useEffect(() => { if (table.current) table.current.scrollTop = 0; }, [page, pageSize, keyword, status]);

  function open(value: typeof dialog, target: HTMLButtonElement) {
    trigger.current = target;
    setNotice('');
    setDialog(value);
  }
  function close() {
    if (dialog === 'create' || dialog?.kind === 'edit') picker.reset();
    setDialog(null);
    requestAnimationFrame(() => trigger.current?.focus());
  }
  function confirmed(saved: KeyView, missingSecret = false) {
    accept(dialog === 'create');
    if (missingSecret) {
      setNotice('「' + saved.name + '」已创建，但未收到完整密钥。如需使用，请先撤销该密钥再创建。');
      close();
    } else if (dialog && dialog !== 'create' && dialog.kind === 'revoke') {
      setNotice('已撤销「' + saved.name + '」');
      close();
    } else if (dialog && dialog !== 'create' && dialog.kind === 'edit') {
      setNotice('已更新「' + saved.name + '」');
      close();
    } else if (dialog && dialog !== 'create' && dialog.kind === 'rate') {
      setNotice('「' + saved.name + '」的请求上限已更新为每秒 ' + saved.requestsPerSecond + ' 次。');
      close();
    }
  }

  return <section className="settings-keys" aria-label="API Key 管理">
    {notice && <p role="status">{notice}</p>}
    {!keys.isError && isForbidden(options.error) ?
      <ErrorMessage message="没有查看授权智能体的权限。"/> :
      !keys.isError && options.isError && <div className="key-options-error" role="alert">
      无法读取可授权的智能体。<Button size="sm" onClick={() => options.refetch()}>重新读取</Button>
    </div>}
    {!dialog && keys.isSuccess && options.isSuccess && !agents.length && <p role="status">当前空间没有可授权的智能体，请先创建智能体。</p>}
    <div className="key-filters">
      <label className="studio-search-field"><Search aria-hidden="true"/>
        <Input type="search" aria-label="搜索名称或智能体" placeholder="搜索名称或智能体" value={search}
          maxLength={128} onChange={event => setSearch(event.target.value)}/>
      </label>
      <Select aria-label="密钥状态" value={status} onValueChange={value => setFilter(value as KeyFilter)}>
        <option value="">全部状态</option>
        <option value="active">有效</option>
        <option value="expired">已过期</option>
        <option value="revoked">已撤销</option>
      </Select>
      <Button variant="default" disabled={!keys.isSuccess || !options.isSuccess || !agents.length}
        onClick={event => open('create', event.currentTarget)}><Plus/>创建 API Key</Button>
    </div>
    {isForbidden(keys.error) ? <ErrorMessage message="没有查看当前空间 API Key 的权限。"/> :
      keys.isError ? <StudioQueryError error="无法读取 API Key 列表。" retry={refresh} busy={busy}/> :
      keys.isPending || searching ? <p role="status">正在读取 API Key…</p> :
      !rows.length && !keyword && !status ? <div className="keys-empty" role="status"><KeyRound/>尚未创建 API Key</div> :
      <>
        {!rows.length ? <div role="status" className="keys-empty">没有匹配的密钥
          <Button onClick={directory.reset}>清除筛选</Button>
        </div> : <div className="studio-table-scroll" ref={table}>
          <table className="studio-table" aria-label="API Key 列表">
            <thead><tr>{['名称', '授权智能体', '状态', '请求上限', '到期时间', '最近使用', '操作'].map(label =>
              <th key={label} scope="col">{label}</th>)}</tr></thead>
            <tbody>{rows.map(item => {
              const status = keyStatus(item, now);
              const apps = keyAgents(item).map(app => app.name);
              return <tr key={item.id}>
                <td data-label="名称">
                  <Button className="key-name" variant="ghost" aria-label={'查看 ' + item.name + ' 详情'}
                    onClick={event => open({kind: 'details', item}, event.currentTarget)}>{item.name}</Button>
                  <small>创建于 {keyDate(item.createdAt)}</small>
                </td>
                <td data-label="授权智能体">{apps.length <= 2 ? apps.join('、') :
                  <details><summary>{apps.length} 个智能体</summary>{apps.map((name, i) =>
                    <div key={item.applicationIds[i]}>{name}</div>)}</details>}</td>
                <td data-label="状态"><span className={'studio-status ' + statusStyle[status]}>{status}</span></td>
                <td data-label="请求上限">{status === '有效' && canEditKey(item) ?
                  <Button className="key-rate" size="sm" variant="ghost" aria-label={'修改 ' + item.name + ' 的请求上限'}
                    title="修改请求上限" onClick={event => open({kind: 'rate', item}, event.currentTarget)}>
                    {item.requestsPerSecond ?? defaultKeyRate} 次/秒
                  </Button> : <span>{item.requestsPerSecond ?? defaultKeyRate} 次/秒</span>}</td>
                <td data-label="到期时间">{keyDate(item.expiresAt)}</td>
                <td data-label="最近使用">{item.lastUsedAt ? keyDate(item.lastUsedAt) : '未使用'}</td>
                <td data-label="操作"><div className="key-actions">
                  <Button variant="ghost" size="icon" className="key-edit" aria-label={'编辑 ' + item.name}
                    title={status === '已过期' ? '编辑并续期' : '编辑'}
                    onClick={event => open({kind: 'edit', item}, event.currentTarget)}><Pencil/></Button>
                  <Button className="key-remove" variant="ghost" size="icon" aria-label={'删除 ' + item.name} title="删除"
                    onClick={event => open({kind: 'delete', item}, event.currentTarget)}><Trash2/></Button>
                </div></td>
              </tr>;
            })}</tbody>
          </table>
        </div>}
        <DirectoryPagination label="API Key" total={keys.data.total} {...pagination} loading={keys.isFetching}/>
      </>}
    {(dialog === 'create' || dialog?.kind === 'edit') && <KeyEditorDialog
      item={dialog === 'create' ? undefined : dialog.item} agents={agents} unavailable={keys.isError || options.isError}
      picker={picker} total={options.data?.total ?? 0} loading={options.isPending || picker.searching}
      onClose={close} onSaved={confirmed} onCheck={refresh}/>}
    {dialog && dialog !== 'create' && (dialog.kind === 'details' ?
      <KeyDetailsDialog item={dialog.item} onClose={close}
        onEdit={() => setDialog({kind: 'edit', item: dialog.item})}
        onRevoke={() => setDialog({kind: 'revoke', item: dialog.item})}
        onDelete={() => setDialog({kind: 'delete', item: dialog.item})}/> :
      dialog.kind === 'rate' ? <EditKeyRateDialog item={dialog.item} onClose={close} onSaved={confirmed} onCheck={keys.refetch}/> :
      dialog.kind !== 'edit' && <KeyConfirmationDialog item={dialog.item} action={dialog.kind} onClose={close}
        onSaved={confirmed} onCheck={keys.refetch} onDeleted={() => {
          accept(false);
          setNotice('已删除「' + dialog.item.name + '」');
          close();
        }}/>)}
  </section>;
}
