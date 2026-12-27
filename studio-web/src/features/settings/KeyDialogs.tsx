import { useRef, useState } from 'react';
import { Check, Copy, Search, X } from 'lucide-react';
import { DirectoryPagination, defaultPageSize } from '@/shared/ui/DirectoryPagination';
import type { KeyPicker } from './useAgentKeys';
import { useKeyRequest, type KeyActions } from './useKeyRequest';
import {
  Button, Dialog, DialogContent, DialogDescription, DialogTitle, ErrorMessage, Field, Input, Select, Textarea,
} from '@/shared/ui';
import { useEditorGuard } from '@/features/studio/useNavigationGuard';
import {
  canEditKey, createKey, defaultKeyRate, expiries, keyAgents, keyDate, keyStatus, parseKeyRate, rateError, updateKey,
  scopeLimit, updateKeyRate, type AgentOption, type KeyView,
} from './agentKeys';

function RateField({value, onChange, locked, error}: {
  value: string; onChange: (value: string) => void; locked: boolean; error?: string;
}) {
  return <Field label="每秒请求上限">
    <Input aria-label="每秒请求上限" inputMode="numeric" value={value} disabled={locked}
      aria-invalid={!!error} onChange={event => onChange(event.target.value)}/>
    <ErrorMessage message={error}/>
  </Field>;
}

export function KeyEditorDialog(props: KeyActions & {
  item?: KeyView;
  agents: AgentOption[]; unavailable: boolean; picker: KeyPicker; total: number; loading: boolean;
}) {
  const {onClose, onSaved, agents, unavailable, picker, total, loading, item} = props;
  const {run, busy, issue, clearIssue, recovery, current, check} = useKeyRequest(props, item ? 'update' : 'create', item?.id);
  const original = current ?? item;
  const expired = original && keyStatus(original, Date.now()) === '已过期';
  const title = item ? '编辑 API Key' : '创建 API Key';
  const [editName, setName] = useState<string>();
  const [days, setDays] = useState(item ? 'keep' : '30');
  const [editRate, setRate] = useState<string>();
  const [editAgents, setSelected] = useState<AgentOption[]>();
  const name = editName ?? original?.name ?? '';
  const rate = editRate ?? String(original?.requestsPerSecond ?? defaultKeyRate);
  const selected = editAgents ?? (original ? keyAgents(original) : []);
  const requestsPerSecond = parseKeyRate(rate);
  const {search, setSearch} = picker;
  const [secret, setSecret] = useState('');
  const [copy, setCopy] = useState<'idle' | 'copied' | 'manual'>('idle');
  const [showErrors, setShowErrors] = useState(false);
  const field = useRef<HTMLTextAreaElement>(null);
  const nameField = useRef<HTMLInputElement>(null);
  const dirty = original
    ? name.trim() !== original.name || days !== 'keep' || requestsPerSecond !== (original.requestsPerSecond ?? defaultKeyRate) ||
      selected.length !== original.applicationIds.length || selected.some(agent => !original.applicationIds.includes(agent.id))
    : !!(name || days !== '30' || selected.length || rate !== String(defaultKeyRate));
  const {guard, requestLeave} = useEditorGuard(dirty && !secret && recovery?.kind !== 'inactive');
  const needsRenewal = expired && days === 'keep';
  const missing = issue?.field === 'agents';
  const readOnly = !!original && !canEditKey(original);
  const locked = busy || !!recovery || readOnly;
  const fixedGrants = !!original?.revokedAt || readOnly;
  const blocked = readOnly || (!fixedGrants && unavailable);
  const nameError = showErrors && !name.trim() ? '请填写密钥名称。' : issue?.field === 'name' ? issue.message : undefined;
  const grantsError = missing ? issue.message : showErrors && !selected.length ? '请至少选择一个智能体。' : undefined;
  function changeSelection(ids: AgentOption[]) {
    clearIssue('agents');
    setSelected(ids);
  }
  const remove = (id: string) => changeSelection(selected.filter(value => value.id !== id));

  function submit() {
    setShowErrors(true);
    if (!name.trim()) nameField.current?.focus();
    if (!name.trim() || !selected.length || missing || blocked || locked || requestsPerSecond === undefined || needsRenewal) return;
    const applicationIds = selected.map(agent => agent.id);
    if (original) {
      if (!dirty) return;
      void run(requestKey => updateKey(requestKey, original, {
        name: name.trim(), applicationIds, requestsPerSecond, expiresInDays: days === 'keep' ? undefined : Number(days),
      }), onSaved);
    } else {
      void run(requestKey => createKey(requestKey, name.trim(), applicationIds, Number(days), requestsPerSecond), result => {
        if (result.secret) setSecret(result.secret);
        onSaved(result.saved, !result.secret);
      });
    }
  }
  async function copyKey() {
    try {
      await navigator.clipboard.writeText(secret);
      setCopy('copied');
    } catch {
      setCopy('manual');
      field.current?.focus();
      field.current?.select();
    }
  }
  function close() {
    if (!busy && !secret) requestLeave(onClose);
  }
  return <>
    <Dialog open onOpenChange={open => { if (!open) close(); }}>
      <DialogContent className="key-dialog" aria-label={secret ? 'API Key 已创建' : title}
        onOpenAutoFocus={event => {if (!readOnly) {event.preventDefault(); nameField.current?.focus();}}}
        onInteractOutside={event => event.preventDefault()}
        onEscapeKeyDown={event => { if (secret || busy) event.preventDefault(); }}>
        {secret ? <>
          <DialogTitle>API Key 已创建</DialogTitle>
          <DialogDescription>「{name.trim()}」的完整密钥仅显示一次，关闭前请妥善保存。</DialogDescription>
          <Textarea ref={field} aria-label="新建 API Key" autoComplete="off" spellCheck={false} readOnly value={secret}/>
          {copy === 'manual' && <p role="alert">无法自动复制，请手动复制选中的密钥。</p>}
          <footer>
            <Button onClick={copyKey}>{copy === 'copied' ? <><Check/>已复制</> : <><Copy/>复制密钥</>}</Button>
            <Button variant="default" onClick={() => {setSecret(''); onClose();}}>已保存，关闭</Button>
          </footer>
        </> : <form onSubmit={event => {event.preventDefault(); submit();}}>
          <header><DialogTitle>{title}</DialogTitle>
            <Button variant="ghost" size="icon" aria-label="关闭" disabled={busy} onClick={close}><X/></Button>
          </header>
          <DialogDescription>{readOnly ? '当前记录缺少有效版本，暂时无法编辑。' :
            original?.revokedAt ? '保存后仍为已撤销，无法使用此密钥发起请求。' :
            original ? '密钥值保持不变。保存后，授权和请求上限立即生效。' : '仅授权选中的智能体。创建后，完整密钥只显示一次。'}</DialogDescription>
          {current && <p role="status">请核对最新设置后再保存。当前为「{current.name}」，{current.requestsPerSecond} 次/秒，
            {current.expiresAt ? keyDate(current.expiresAt) + ' 到期' : '长期有效'}，已授权 {keyAgents(current).map(app => app.name).join('、')}。</p>}
          <div className="key-basics">
            <Field label="密钥名称">
              <Input ref={nameField} aria-label="密钥名称" value={name} placeholder="例如，客服系统" maxLength={80}
                disabled={locked} aria-invalid={!!nameError} onChange={event => {clearIssue('name'); setName(event.target.value);}}/>
              <ErrorMessage message={nameError}/>
            </Field>
            <Field label="有效期">
              <Select value={days} aria-label="有效期" disabled={locked} aria-invalid={issue?.field === 'days'}
                onValueChange={value => {clearIssue('days'); setDays(value);}}>
                {original && <option value="keep" disabled={expired}>{expired ? '请选择' : original.expiresAt ? '保持原值' : '长期'}</option>}
                {expiries.filter(day => day !== 0 || original?.expiresAt !== null).map(day => <option key={day} value={day}>{day ? day + ' 天' : '长期'}</option>)}
              </Select>
              {issue?.field === 'days' && <ErrorMessage message={issue.message}/>}
            </Field>
            <RateField value={rate} locked={locked} onChange={value => {clearIssue('rate'); setRate(value);}}
              error={showErrors && requestsPerSecond === undefined ? rateError : issue?.field === 'rate' ? issue.message : undefined}/>
          </div>
          {original && <p className="key-expiry-hint" role="status">{needsRenewal ? '密钥已过期，请选择新的有效期以续期。' :
            days === 'keep' ? original.expiresAt ? '到期时间为 ' + keyDate(original.expiresAt) : '当前有效期为长期。' :
            days === '0' ? '有效期将改为长期。' : '新的有效期从保存时起算。'}</p>}
          {fixedGrants ? <>
            <div className="key-scope-heading"><strong>授权智能体</strong></div>
            <p>{selected.map(agent => agent.name).join('、')}</p>
          </> : <>
          <div className="key-scope-heading"><strong>授权智能体</strong>
            <span aria-live="polite">已选 {selected.length} / {scopeLimit}</span>
            {selected.length > 0 && <Button variant="ghost" size="sm" disabled={locked} onClick={() => changeSelection([])}>清空</Button>}
          </div>
          {selected.length > 0 && <div className="key-selection">
            {selected.map(({id, name}) => <Button key={id} size="sm" disabled={locked}
              aria-label={'移除 ' + name} onClick={() => remove(id)}>
              <span>{name}</span><X/>
            </Button>)}
          </div>}
          <label className="studio-search-field"><Search aria-hidden="true"/>
            <Input type="search" aria-label="搜索可授权的智能体" placeholder="搜索智能体" value={search}
              disabled={locked} maxLength={128} onChange={event => setSearch(event.target.value)}/>
          </label>
          <div className="key-options" role="group" aria-label="授权智能体" aria-invalid={!!grantsError}>
            {unavailable ? <p role="alert">无法读取智能体列表。<Button size="sm" onClick={() => props.onCheck()}>重新读取</Button></p> :
              loading ? <p role="status">正在读取智能体…</p> :
              !agents.length ? <p role="status">没有匹配的智能体</p> :
              agents.map(item => {
                const checked = selected.some(agent => agent.id === item.id);
                return <label key={item.id}>
                  <input type="checkbox" checked={checked} disabled={locked || (!checked && selected.length >= scopeLimit)}
                    onChange={() => checked ? remove(item.id) : changeSelection([...selected, item])}/>
                  {item.name}
                </label>;
              })}
          </div>
          {total > defaultPageSize && <DirectoryPagination label="授权智能体" total={total}
            {...picker.pagination} loading={loading || locked}/>}
          </>}
          <ErrorMessage message={grantsError}/>
          {!issue?.field && <ErrorMessage message={issue?.message}/>}
          <footer>
            <Button disabled={busy} onClick={close}>取消</Button>
            {recovery ? recovery.kind !== 'inactive' &&
              <Button disabled={busy} onClick={check}>{recovery.kind === 'conflict' ? '刷新列表' : '核对结果'}</Button> :
              <Button type="submit" variant="default" loading={busy} loadingLabel={item ? '保存中…' : '创建中…'}
                disabled={blocked || missing || needsRenewal || (!!item && !dirty)}>
                {item ? expired ? '保存并续期' : '保存' : '创建密钥'}
              </Button>}
          </footer>
        </form>}
      </DialogContent>
    </Dialog>
    {guard}
  </>;
}

export function EditKeyRateDialog(props: KeyActions & {item: KeyView}) {
  const {item, onClose, onSaved} = props;
  const {run, busy, issue, clearIssue, recovery, current, check} = useKeyRequest(props, 'rate-limit', item.id);
  const latest = current ?? item;
  const initial = latest.requestsPerSecond ?? defaultKeyRate;
  const [rate, setRate] = useState(String(initial));
  const requestsPerSecond = parseKeyRate(rate);
  const {guard, requestLeave} = useEditorGuard(requestsPerSecond !== initial && recovery?.kind !== 'inactive');
  function close() {
    if (!busy) requestLeave(onClose);
  }
  return <>
    <Dialog open onOpenChange={open => {if (!open) close();}}>
      <DialogContent className="key-dialog confirm-dialog" aria-label="修改请求上限">
        <form onSubmit={event => {
          event.preventDefault();
          if (requestsPerSecond === undefined || requestsPerSecond === initial) return;
          void run(requestKey => updateKeyRate(requestKey, latest, requestsPerSecond), onSaved);
        }}>
          <DialogTitle>修改请求上限</DialogTitle>
          <DialogDescription>「{item.name}」授权的智能体共用此上限。</DialogDescription>
          {current && <p role="status">最新上限为每秒 {initial} 次，请核对后保存。</p>}
          <RateField value={rate} locked={busy || !!recovery} onChange={value => {clearIssue('rate'); setRate(value);}}
            error={requestsPerSecond === undefined ? rateError : issue?.field === 'rate' ? issue.message : undefined}/>
          {!issue?.field && <ErrorMessage message={issue?.message}/>}
          <footer>
            <Button disabled={busy} onClick={close}>{recovery?.kind === 'inactive' ? '关闭' : '取消'}</Button>
            {recovery ? recovery.kind !== 'inactive' &&
              <Button disabled={busy} onClick={check}>{recovery.kind === 'conflict' ? '刷新列表' : '核对结果'}</Button> :
              <Button type="submit" variant="default" loading={busy} loadingLabel="保存中…"
                disabled={requestsPerSecond === undefined || requestsPerSecond === initial}>保存</Button>}
          </footer>
        </form>
      </DialogContent>
    </Dialog>
    {guard}
  </>;
}
