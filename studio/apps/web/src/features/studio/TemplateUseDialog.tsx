import { useRef, useState } from 'react';
import { useQueryClient } from '@tanstack/react-query';
import { Button, Dialog, DialogContent, DialogDescription, DialogTitle, ErrorMessage, Field, Input } from '../../../../../packages/ui';
import type { DesignDocument } from '../../../../../packages/contracts/agent/design-documents';
import { api, errorText } from '../../api';
import { clientUuid } from '../../uuid';

export type ApplicationTemplateRecord = { id: string; versionId: string; revision: number; document: Extract<DesignDocument, { kind: 'application_template' }> };
export const templateCategories = { general: '通用', customer_service: '客服', knowledge: '知识', business: '业务' };

/** 首页与模板中心共用同一固定版本复制流程，不生成假草稿、不自动运行。 */
export function TemplateUseDialog({ template, onClose, onHref }: { template: ApplicationTemplateRecord; onClose: () => void; onHref: (href: string) => void }) {
  const client = useQueryClient();
  const [returnFocus] = useState(() => document.activeElement instanceof HTMLElement ? document.activeElement : null);
  const [name, setName] = useState(template.document.name.slice(0, 60));
  const [busy, setBusy] = useState(false), [error, setError] = useState('');
  const pending = useRef<{ body: string; key: string } | null>(null);
  const copy = async () => {
    if (!name.trim() || busy) return;
    const body = JSON.stringify({ versionId: template.versionId, name: name.trim() });
    if (!pending.current || pending.current.body !== body) pending.current = { body, key: clientUuid() };
    setBusy(true); setError('');
    try {
      const result = await api<{ applicationId: string }>(`/studio/design-documents/${template.id}/use-template`, { method: 'POST', headers: { 'Idempotency-Key': pending.current.key }, body });
      await Promise.all([client.invalidateQueries({ queryKey: ['agent-applications'] }), client.invalidateQueries({ queryKey: ['studio-overview'] })]);
      onClose(); onHref(`#agent?view=member&application=${result.applicationId}`);
    } catch (cause) { setError(errorText(cause)); } finally { setBusy(false); }
  };
  return <Dialog open onOpenChange={open => { if (!open && !busy) onClose(); }}><DialogContent className="studio-confirm-dialog" onCloseAutoFocus={event => { event.preventDefault(); returnFocus?.focus(); }}>
    <DialogTitle>使用 {template.document.name}</DialogTitle><DialogDescription>新建独立草稿，不修改模板；运行前需重新选择模型和资源。</DialogDescription>
    <form onSubmit={event => { event.preventDefault(); void copy(); }}><Field label="新应用名称"><Input aria-label="新应用名称" autoFocus value={name} required maxLength={60} onChange={event => setName(event.target.value)} /></Field><ErrorMessage message={error} />
      <div className="dialog-actions"><Button disabled={busy} onClick={onClose}>取消</Button><Button type="submit" variant="default" disabled={busy || !name.trim()}>{busy ? '创建中…' : '创建草稿'}</Button></div>
    </form>
  </DialogContent></Dialog>;
}
