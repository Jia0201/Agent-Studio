import { useRef, useState } from 'react';
import { Check, ChevronDown, Upload, X } from 'lucide-react';
import { AgentMascot, mascots } from './AgentMascot';
import {
  Button, Dialog, DialogClose, DialogContent, DialogDescription, DialogTitle, DialogTrigger,
} from '@/shared/ui';
import { AGENT_BUILTIN_ICONS, type AgentIcon } from '@agent-studio/contracts/legacy/agent/applications';
import { useIconUpload } from '@/shared/lib/useIconUpload';

export function AgentAvatar({ icon }: { icon?: AgentIcon }) {
  if (icon?.kind === 'upload') return <img src={`/api/agent-icons/${encodeURIComponent(icon.assetId)}`} alt="智能体图标"/>;
  return <AgentMascot name={icon?.name ?? 'bot'} />;
}

export function AgentIconPicker({ value, onChange, label = '智能体图标' }: {
  value?: AgentIcon;
  onChange: (icon: AgentIcon) => void;
  label?: string;
}) {
  const [open, setOpen] = useState(false);
  const {busy, error, clearError, choose, input} = useIconUpload(icon => {
    onChange(icon);
    setOpen(false);
  });
  const selectedButton = useRef<HTMLButtonElement>(null);
  const selected = value?.kind === 'upload' ? null : value?.name ?? 'bot';
  const current = selected ? mascots[selected]?.label ?? '智能助手' : '自定义图片';

  return (
    <div className="as-field as-icon-picker">
      <span className="as-field-label">{label}</span>
      <Dialog open={open} onOpenChange={next => {
        if (!busy) { setOpen(next); clearError(); }
      }}>
        <DialogTrigger asChild>
          <button type="button" className="as-icon-picker-trigger" aria-label={`选择${label}，当前为${current}`}>
            <span className="as-member-avatar"><AgentAvatar icon={value}/></span>
            {current}
            <ChevronDown aria-hidden="true" />
          </button>
        </DialogTrigger>
        <DialogContent className="as-icon-dialog" onOpenAutoFocus={event => {
          if (selectedButton.current) {
            event.preventDefault();
            selectedButton.current.focus();
          }
        }}>
          <header>
            <DialogTitle>选择{label}</DialogTitle>
            <DialogClose asChild>
              <Button variant="ghost" size="icon" aria-label="关闭" disabled={busy}><X /></Button>
            </DialogClose>
          </header>
          <div className="as-icon-grid" role="group" aria-label="内置图标">
            {AGENT_BUILTIN_ICONS.map(name => {
              return (
                <button key={name} type="button" disabled={busy} aria-pressed={selected === name}
                  ref={selected === name ? selectedButton : undefined}
                  onClick={() => {
                    if (selected !== name) onChange({ kind: 'builtin', name });
                    setOpen(false);
                  }}>
                  <AgentMascot name={name} />
                  {mascots[name].label}
                  {selected === name && <Check className="as-icon-check" aria-hidden="true" />}
                </button>
              );
            })}
          </div>
          <footer>
            <Button onClick={choose} disabled={busy}>
              <Upload />{busy ? '正在上传…' : '上传图片'}
            </Button>
            <input {...input} aria-label="上传智能体图标" />
            <DialogDescription>PNG、JPEG 或 WebP，最大 5MB</DialogDescription>
            {error && <p role="alert">{error}</p>}
          </footer>
        </DialogContent>
      </Dialog>
    </div>
  );
}
