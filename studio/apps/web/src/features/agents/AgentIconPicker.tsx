import { useState } from 'react';
import { Bot, Headphones, Sparkles, Briefcase, BookOpen, Code, Heart, Globe, Upload } from 'lucide-react';
import { Dialog, DialogContent, DialogDescription, DialogTitle } from '../../../../../packages/ui';
import type { AgentIcon } from '../../../../../packages/contracts/agent/applications';
import { api, errorText } from '../../api';

const icons = { bot: Bot, headset: Headphones, sparkles: Sparkles, briefcase: Briefcase, book: BookOpen, code: Code, heart: Heart, globe: Globe };
const labels = { bot: '智能助手', headset: '客服', sparkles: '创作', briefcase: '办公', book: '知识', code: '代码', heart: '关怀', globe: '探索' };
export function AgentAvatar({ icon }: { icon?: AgentIcon }) {
  if (icon?.kind === 'upload') return <img src={`/api/agent-icons/${icon.assetId}`} alt="智能体图标"/>;
  const Icon = icons[icon?.name ?? 'bot']; return <Icon aria-hidden="true"/>;
}
export function AgentIconPicker({ value, onChange, label = '智能体图标' }: { value?: AgentIcon; onChange: (icon: AgentIcon) => void; label?: string }) {
  const [open, setOpen] = useState(false), [busy, setBusy] = useState(false), [error, setError] = useState('');
  const upload = async (file?: File) => {
    if (!file || busy) return;
    if (!['image/png', 'image/jpeg', 'image/webp'].includes(file.type) || file.size > 5 * 1024 * 1024) { setError('请选择不超过 5MB 的 PNG、JPEG 或 WebP 图片'); return; }
    setBusy(true); setError('');
    try { const body = new FormData(); body.append('file', file); const icon = await api<AgentIcon>('/agent-icons', { method: 'POST', body }); onChange(icon); setOpen(false); }
    catch (cause) { setError(errorText(cause)); } finally { setBusy(false); }
  };
  return <div className="as-field as-icon-picker"><span className="as-field-label">{label}</span><button type="button" className="as-button as-icon-picker-trigger" onClick={() => setOpen(true)}><span className="as-member-avatar"><AgentAvatar icon={value}/></span>选择图标</button>
    <Dialog open={open} onOpenChange={next => { if (!busy) { setOpen(next); setError(''); } }}><DialogContent><DialogTitle>选择智能体图标</DialogTitle><DialogDescription>使用内置图标，或上传图片。上传图片将安全处理后归档到私有存储。</DialogDescription><div className="as-icon-grid">{Object.entries(icons).map(([name, Icon]) => <button type="button" className="as-button" key={name} disabled={busy} aria-pressed={value?.kind === 'builtin' && value.name === name} onClick={() => { onChange({ kind: 'builtin', name: name as keyof typeof icons }); setOpen(false); }}><Icon/>{labels[name as keyof typeof labels]}</button>)}</div><label className="as-button"><Upload/>{busy ? '正在上传…' : '上传图片'}<input className="sr-only" aria-label="上传智能体图标" disabled={busy} type="file" accept="image/png,image/jpeg,image/webp" onChange={event => { void upload(event.target.files?.[0]); event.target.value = ''; }}/></label><p className="as-muted">PNG、JPEG、WebP，最大 5MB</p>{error && <p role="alert">{error}</p>}</DialogContent></Dialog>
  </div>;
}
