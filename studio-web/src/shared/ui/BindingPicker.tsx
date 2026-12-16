import { useId, useRef, useState, type ReactNode } from 'react';
import { ChevronLeft, ChevronRight, Search } from 'lucide-react';
import { Button, Input } from './primitives';
import './binding-picker.css';

type Choice = {
  key: string;
  name: string;
  label?: string;
  detail: string;
  checked: boolean;
  disabled: boolean;
  toggle: () => void;
};

type BindingPickerProps = {
  title: string;
  icon: ReactNode;
  selectedCount: number;
  limit: number;
  choices: Choice[];
  state?: ReactNode;
  children?: ReactNode;
};

const pageSize = 12;

// Callers own the complete selection and revision checks. Searching and paging only affect display.
export function BindingPicker({
  title, icon, selectedCount, limit, choices, state, children,
}: BindingPickerProps) {
  const heading = useId();
  const toolbar = useRef<HTMLElement>(null);
  const [query, setQuery] = useState('');
  const [page, setPage] = useState(1);
  const needle = query.trim().toLowerCase();
  const matches = needle ? choices.filter(item => item.name.toLowerCase().includes(needle)) : choices;
  const totalPages = Math.max(1, Math.ceil(matches.length / pageSize));
  const current = Math.min(page, totalPages);
  const visible = matches.slice((current - 1) * pageSize, current * pageSize);

  function goTo(next: number) {
    setPage(next);
    toolbar.current?.scrollIntoView?.({ block: 'nearest' });
  }

  return <section className="binding-picker" aria-labelledby={heading}>
    <header ref={toolbar} className="binding-picker__toolbar">
      <h3 id={heading}>{icon}{title}</h3>
      <div role="search" aria-label={title} className="binding-picker__search">
        <Input type="search" aria-label={'搜索' + title} placeholder={'搜索' + title}
          value={query} onChange={event => { setQuery(event.target.value); setPage(1); }}
          onKeyDown={event => {
            if (event.key === 'Enter' && !event.nativeEvent.isComposing) {
              event.preventDefault();
              goTo(1);
            }
          }}/>
        <Button size="icon" variant="ghost" aria-label="搜索" onClick={() => goTo(1)}>
          <Search aria-hidden="true"/>
        </Button>
      </div>
      <span className="binding-picker__count" aria-live="polite">已关联 {selectedCount} 项</span>
    </header>
    {state ?? <>
      {children}
      {selectedCount >= limit && <p role="status">最多关联 {limit} 项，请先取消已选项再添加。</p>}
      {visible.length ? <>
        <div className="binding-picker__grid">
          {visible.map(item => <label className="binding-picker__choice" key={item.key}>
            <input type="checkbox" aria-label={item.label} checked={item.checked}
              disabled={item.disabled} onChange={item.toggle}/>
            <span>
              <strong title={item.name}>{item.name}</strong>
              <small>{item.detail}</small>
            </span>
          </label>)}
        </div>
        <footer className="binding-picker__pager">
          <span aria-live="polite">共 {matches.length} 项</span>
          <Button size="sm" aria-label="上一页" disabled={current === 1}
            onClick={() => goTo(current - 1)}><ChevronLeft aria-hidden="true"/></Button>
          <span>{current} / {totalPages}</span>
          <Button size="sm" aria-label="下一页" disabled={current === totalPages}
            onClick={() => goTo(current + 1)}><ChevronRight aria-hidden="true"/></Button>
        </footer>
      </> : <p className="binding-picker__empty" role="status">
        {choices.length ? <>没有匹配的{title}<Button size="sm" onClick={() => { setQuery(''); setPage(1); }}>清空搜索</Button></>
          : <>暂无可关联的{title}</>}
      </p>}
    </>}
  </section>;
}
