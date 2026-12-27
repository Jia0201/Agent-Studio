import { useMemo, useRef, useState, type KeyboardEvent } from 'react';
import { Box, Check, ChevronDown, Search } from 'lucide-react';
import { Button, Input, Popover, PopoverContent, PopoverTrigger } from '@/shared/ui';

export type ModelOption = {
  id: string;
  name: string;
  model: string;
  provider: string;
  disabled?: boolean;
  reason?: string;
};

type Props = {
  side: 'A' | 'B';
  showSide?: boolean;
  showModelId?: boolean;
  placeholder?: string;
  value?: string;
  options: ModelOption[];
  disabled?: boolean;
  onChange: (id: string) => void;
};

export function ModelPicker({
  side, showSide = true, showModelId = false, placeholder = '选择模型配置',
  value, options, disabled, onChange,
}: Props) {
  const [open, setOpen] = useState(false);
  const [query, setQuery] = useState('');
  const search = useRef<HTMLInputElement>(null);
  const list = useRef<HTMLDivElement>(null);
  const selected = options.find(option => option.id === value);
  const label = showSide ? `模型 ${side}` : '模型';
  const groups = useMemo(() => {
    const needle = query.trim().toLowerCase();
    const providers = new Map<string, ModelOption[]>();
    for (const option of options) {
      const text = [option.name, option.model, option.provider].join(' ').toLowerCase();
      if (!text.includes(needle)) continue;
      const items = providers.get(option.provider) ?? [];
      items.push(option);
      providers.set(option.provider, items);
    }
    return Array.from(providers);
  }, [options, query]);

  const changeOpen = (next: boolean) => {
    setOpen(next);
    if (!next) setQuery('');
  };

  const move = (event: KeyboardEvent) => {
    if (event.key !== 'ArrowDown' && event.key !== 'ArrowUp') return;
    event.preventDefault();
    const enabled = Array.from(list.current?.querySelectorAll<HTMLButtonElement>('button:enabled') ?? []);
    if (!enabled.length) return;
    const index = enabled.findIndex(button => button === document.activeElement);
    const step = event.key === 'ArrowDown' ? 1 : -1;
    const first = step > 0 ? 0 : enabled.length - 1;
    enabled[index < 0 ? first : (index + step + enabled.length) % enabled.length].focus();
  };

  const display = selected?.name || selected?.model || placeholder;
  const details = selected && selected.model !== display ? `${display} · ${selected.model}` : display;

  return (
    <div className={`model-picker ${showSide ? '' : 'model-picker-full'}`}>
      <Popover open={open} onOpenChange={changeOpen}>
        <PopoverTrigger asChild>
          <Button className="model-picker-trigger" aria-label={label} aria-haspopup="listbox"
            title={details} disabled={disabled}>
            {showSide ? <span className="side-tag" aria-hidden="true">{side}</span> : <Box aria-hidden="true" />}
            <span className="model-picker-name">{showModelId ? details : display}</span>
            <ChevronDown aria-hidden="true" />
          </Button>
        </PopoverTrigger>
        <PopoverContent className="model-picker-popover" align="start" collisionPadding={12}
          onOpenAutoFocus={event => {
            event.preventDefault();
            search.current?.focus();
          }}>
          <div className="model-search">
            <Search aria-hidden="true" />
            <Input ref={search} data-model-search={side} aria-label={`搜索${label}`}
              value={query} onChange={event => setQuery(event.target.value)}
              onKeyDown={move} placeholder="搜索模型名称、ID 或厂商" />
          </div>
          <div ref={list} className="model-options" role="listbox" aria-label={`${label} 选项`} onKeyDown={move}>
            {groups.map(([provider, items]) => (
              <div className="model-group" key={provider}>
                <div className="model-group-label">{provider}</div>
                {items.map(option => (
                  <button key={option.id} type="button" role="option" aria-selected={option.id === value}
                    disabled={option.disabled} onClick={() => {
                      onChange(option.id);
                      changeOpen(false);
                    }}>
                    <span>
                      <strong title={option.name}>{option.name}</strong>
                      {(option.model !== option.name || option.reason) && (
                        <small>{[option.model !== option.name && option.model, option.reason].filter(Boolean).join(' · ')}</small>
                      )}
                    </span>
                    {option.id === value && <Check aria-hidden="true" />}
                  </button>
                ))}
              </div>
            ))}
            {!groups.length && <p className="model-no-results">{options.length ? '没有匹配的模型' : '暂无模型配置'}</p>}
          </div>
        </PopoverContent>
      </Popover>
    </div>
  );
}
