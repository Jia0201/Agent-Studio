import { BookOpenText, ChevronRight } from 'lucide-react';
import { Button } from '@/shared/ui';
import { BindingPicker } from '@/shared/ui/BindingPicker';
import { message, scopeLabel, useCatalog, type Pin } from './api';
import './knowledge.css';

const same = (a: Pin, b: Pin) => a.id === b.id && a.revision === b.revision;

export function BindingNames({pins}: {pins: Pin[]}) {
  const catalog = useCatalog();
  if (catalog.isPending) return <>正在读取知识库…</>;
  if (catalog.isError) return <button onClick={() => void catalog.refetch()}>加载失败，重试</button>;
  return <>{pins.map(pin => catalog.data.items.find(item => same(item, pin))?.name || '知识库暂不可用').join('、')}</>;
}

export function KnowledgeBinding({value = [], onChange, locked, blocked, manage, editor}: {
  value?: Pin[]; onChange: (next: Pin[]) => void; locked: boolean; blocked?: boolean; manage?: () => void; editor?: boolean;
}) {
  const catalog = useCatalog();
  const rows = catalog.data?.items ?? [];
  const missing = value.filter(pin => !rows.some(b => same(b, pin)));
  const choices = rows.map(b => {
    const checked = value.some(pin => same(pin, b));
    return {
      key: b.id,
      name: b.name,
      label: '挂载 ' + b.name,
      detail: b.documentCount + ' 份文档 · ' + scopeLabel(b),
      checked,
      disabled: locked || (!checked && (blocked || value.length >= 8 || value.some(p => p.id === b.id))),
      toggle: () => onChange(checked ? value.filter(pin => !same(pin, b)) : [...value, {id: b.id, revision: b.revision}]),
    };
  });
  const state = catalog.isPending ? <p role="status">正在读取知识库…</p> : catalog.isError ?
    <p role="alert">{message(catalog.error)} <Button size="sm" onClick={() => void catalog.refetch()}>重试</Button></p> : null;
  const warning = missing.length > 0 && <p role="alert" className={editor ? 'binding-picker__warning' : undefined}>
    有 {missing.length} 项知识库或版本暂不可用。
    <Button disabled={locked || catalog.isFetching} size="sm"
      onClick={() => onChange(value.filter(v => !missing.includes(v)))}>移除不可用引用</Button>
  </p>;
  if (editor) return <BindingPicker title="知识库" icon={<BookOpenText aria-hidden="true"/>}
    choices={choices} limit={8} selectedCount={value.length} state={state}>
    {blocked && <p>仅入口智能体可以使用知识库。切换负责人前，请先移除原有挂载。</p>}
    {warning}
  </BindingPicker>;
  return <section className="kb-bind">
    <header><h3><BookOpenText/>知识库</h3><span>已挂载 {value.length} / 8</span></header>
    <p>{blocked ? '仅入口智能体可以使用知识库。切换负责人前，请先移除原有挂载。' :
      '对话时从所选库中检索资料。新增和移除文档后，下一轮使用最新可见内容。'}</p>
    {state ??
      <>
        {!rows.length && <p>当前租户没有可用的知识库。</p>}
        {choices.map(item => <label key={item.key}>
          <BookOpenText/><span>{item.name}<small>{item.detail}</small></span>
          <input type="checkbox" checked={item.checked} disabled={item.disabled}
            aria-label={item.label} onChange={item.toggle}/>
        </label>)}
        {warning}
      </>}
    {manage ? <Button onClick={manage}>管理知识库<ChevronRight/></Button> :
      <a href="/knowledge" target="_blank" rel="noopener noreferrer">在新窗口管理知识库<ChevronRight/></a>}
  </section>;
}
