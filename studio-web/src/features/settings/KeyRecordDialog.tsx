import { X } from 'lucide-react';
import { Button, Dialog, DialogContent, DialogDescription, DialogTitle, ErrorMessage } from '@/shared/ui';
import { canEditKey, defaultKeyRate, deleteKeyRecord, keyAgents, keyDate, keyStatus, revokeKey, type KeyView } from './agentKeys';
import { useKeyRequest, type KeyActions } from './useKeyRequest';

export function KeyDetailsDialog({item, onClose, onEdit, onRevoke, onDelete}: {
  item: KeyView; onClose: () => void; onEdit: () => void; onRevoke: () => void; onDelete: () => void;
}) {
  const status = keyStatus(item, Date.now());
  return <Dialog open onOpenChange={open => {if (!open) onClose();}}>
    <DialogContent className="key-dialog confirm-dialog" aria-label="API Key 详情">
      <header>
        <DialogTitle>API Key 详情</DialogTitle>
        <Button variant="ghost" size="icon" aria-label="关闭" onClick={onClose}><X/></Button>
      </header>
      <DialogDescription>{item.name}</DialogDescription>
      <dl className="key-facts">
        <dt>状态</dt><dd>{status}</dd>
        <dt>请求上限</dt><dd>{item.requestsPerSecond ?? defaultKeyRate} 次/秒</dd>
        <dt>创建时间</dt><dd>{keyDate(item.createdAt)}</dd>
        <dt>到期时间</dt><dd>{keyDate(item.expiresAt)}</dd>
        {item.revokedAt && <><dt>撤销时间</dt><dd>{keyDate(item.revokedAt)}</dd></>}
        <dt>最近使用</dt><dd>{item.lastUsedAt ? keyDate(item.lastUsedAt) : '未使用'}</dd>
        <dt>授权智能体</dt><dd>{keyAgents(item).map(app => app.name).join('、')}</dd>
      </dl>
      <footer>
        <Button className="key-remove" variant="ghost" onClick={onDelete}>删除</Button>
        {status === '有效' && <Button onClick={onRevoke}>撤销</Button>}
        {canEditKey(item) && <Button variant="default" onClick={onEdit}>编辑</Button>}
      </footer>
    </DialogContent>
  </Dialog>;
}

export function KeyConfirmationDialog(props: KeyActions & {
  item: KeyView; action: 'revoke' | 'delete'; onDeleted: () => void;
}) {
  const {item, action, onSaved, onClose, onDeleted} = props;
  const {run, busy, issue, recovery, check} = useKeyRequest(props, action, item.id, onDeleted);
  const removing = action === 'delete';
  const label = removing ? '删除' : '撤销';
  const active = keyStatus(item, Date.now()) === '有效';
  function confirm() {
    if (removing) void run(() => deleteKeyRecord(item.id), onDeleted);
    else void run(() => revokeKey(item.id), onSaved);
  }
  return <Dialog open onOpenChange={open => {if (!open && !busy) onClose();}}>
    <DialogContent className="key-dialog confirm-dialog" aria-label={label + ' ' + item.name}>
      <DialogTitle>{label}「{item.name}」？</DialogTitle>
      <DialogDescription>{removing ? '删除后，此记录将从列表移除。' : ''}
        {active && '使用此密钥的新请求将被拒绝。已开始的任务会继续运行。'}此操作无法撤回。</DialogDescription>
      <p>创建于 {keyDate(item.createdAt)}</p>
      <strong>授权智能体（{item.applicationIds.length}）</strong>
      <ul>{keyAgents(item).map(app => <li key={app.id}>{app.name}</li>)}</ul>
      <ErrorMessage message={issue?.message}/>
      <footer>
        <Button disabled={busy} onClick={onClose}>取消</Button>
        {recovery ? recovery.kind === 'pending' && <Button disabled={busy} onClick={check}>核对结果</Button> :
          <Button className="studio-btn-danger" loading={busy} loadingLabel={label + '中…'} onClick={confirm}>确认{label}</Button>}
      </footer>
    </DialogContent>
  </Dialog>;
}
