import { useRef, useState } from 'react';
import { Check, ChevronDown, type LucideIcon } from 'lucide-react';
import { Popover, PopoverContent, PopoverTrigger } from './primitives';
import './mode-picker.css';

type ModePickerProps<T extends string> = {
  mode: T;
  choices: Record<T, { label: string; help: string; icon: LucideIcon }>;
  onChange: (value: T) => void;
  disabled?: boolean;
  prefix?: string;
  title: string;
  hideTitle?: boolean;
  footer?: string;
  triggerLabel?: string;
  className?: string;
};

export function ModePicker<T extends string>({
  mode, choices, onChange, disabled, prefix, title, hideTitle, footer, triggerLabel, className = '',
}: ModePickerProps<T>) {
  const [open, setOpen] = useState(false);
  const selected = useRef<HTMLButtonElement>(null);
  const { icon: Icon, label } = choices[mode];
  return <Popover open={open && !disabled} onOpenChange={setOpen}>
    <PopoverTrigger asChild>
      <button type="button" disabled={disabled} className={('ab-mode ' + className).trim()} data-mode={mode}
        aria-label={triggerLabel ?? title + '，' + label} aria-description={triggerLabel ? label : undefined}>
        <Icon aria-hidden="true"/>{prefix ? prefix + ' · ' : ''}{label}<ChevronDown aria-hidden="true"/>
      </button>
    </PopoverTrigger>
    <PopoverContent align="start" side="top" collisionPadding={12} className="ab-mode-list"
      aria-label={'选择' + title} onOpenAutoFocus={event => {
        if (selected.current) { event.preventDefault(); selected.current.focus(); }
      }} onKeyDown={event => {
        if (!['ArrowDown','ArrowUp','Home','End'].includes(event.key)) return;
        event.preventDefault();
        const buttons = [...event.currentTarget.querySelectorAll('button')];
        const index = buttons.findIndex(node => node === event.target);
        const next = event.key === 'Home' ? 0 : event.key === 'End' ? buttons.length - 1
          : (index + (event.key === 'ArrowDown' ? 1 : -1) + buttons.length) % buttons.length;
        buttons[next]?.focus();
      }}>
      {!hideTitle && <strong>{title}</strong>}
      {(Object.keys(choices) as T[]).map(key => {
        const { icon: ChoiceIcon, label, help } = choices[key];
        return <button type="button" key={key} ref={key === mode ? selected : undefined}
          aria-pressed={key === mode} disabled={disabled} onClick={() => { onChange(key); setOpen(false); }}>
          <ChoiceIcon aria-hidden="true"/><span>{label}<small>{help}</small></span>
          {key === mode && <Check aria-hidden="true"/>}
        </button>;
      })}
      {footer && <p>{footer}</p>}
    </PopoverContent>
  </Popover>;
}
