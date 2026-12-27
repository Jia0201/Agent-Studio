import { useEffect, useState } from 'react';
import { ArrowLeft, ChevronRight, Plus, X } from 'lucide-react';
import { DirectoryPagination } from '@/shared/ui/DirectoryPagination';
import {
  Button, Dialog, DialogContent, DialogDescription, DialogTitle, Input, StudioQueryError, Tooltip,
} from '@/shared/ui';
import { formatDate } from '@/shared/api/client';
import { promptHref, promptSnapshot, type PromptSnapshot, type PromptTemplate } from '@/shared/lib/promptTypes';
import { usePromptDirectory } from './usePromptDirectory';
import '@/shared/styles/prompts.css';

type InsertMode = 'replace' | 'insert' | 'append';
type PickerProps = {
  open: boolean;
  onOpenChange: (open: boolean) => void;
  currentValue: string;
  selectionStart?: number;
  selectionEnd?: number;
  system?: boolean;
  onApply: (value: string, snapshot: PromptSnapshot) => void;
};

export function PromptTemplatePickerDialog({
  open, onOpenChange, currentValue, selectionStart, selectionEnd, system = false, onApply,
}: PickerProps) {
  const [search, setSearch] = useState('');
  const [creating, setCreating] = useState(false);
  const [selected, setSelected] = useState<PromptTemplate | null>(null);
  const [mode, setMode] = useState<InsertMode>('replace');
  const { query, pagination, resetPage } = usePromptDirectory({ search, enabled: open });
  useEffect(() => {
    if (!open) return;
    setSelected(null);
    resetPage();
    setMode(currentValue ? (system ? 'append' : 'insert') : 'replace');
  }, [open, currentValue, system, resetPage]);

  // Creating in a separate tab keeps the current composer intact. Re-read once on return.
  const { refetch } = query;
  useEffect(() => {
    if (!open || !creating) return;
    const onFocus = () => {
      setCreating(false);
      void refetch();
    };
    window.addEventListener('focus', onFocus, { once: true });
    return () => window.removeEventListener('focus', onFocus);
  }, [creating, open, refetch]);

  const snapshot = selected && promptSnapshot(selected);
  const apply = () => {
    if (!snapshot) return;
    const start = selectionStart ?? currentValue.length;
    const end = selectionEnd ?? start;
    const text = snapshot.renderedPrompt;
    const value = mode === 'replace' ? text : mode === 'append'
      ? currentValue + (currentValue ? '\n' : '') + text
      : currentValue.slice(0, start) + text + currentValue.slice(end);
    onApply(value, snapshot);
    onOpenChange(false);
  };

  return <Dialog open={open} onOpenChange={onOpenChange}>
    <DialogContent className="prompt-picker-dialog">
      <header className="prompt-dialog-heading">
        <DialogTitle>选择提示词</DialogTitle>
        <DialogDescription className="sr-only">选择提示词并插入输入框</DialogDescription>
        <Tooltip content="关闭"><Button size="icon" variant="ghost" aria-label="关闭提示词选择" onClick={() => onOpenChange(false)}><X/></Button></Tooltip>
      </header>
      <div className="prompt-picker-filters">
        {selected ? <Button variant="ghost" onClick={() => setSelected(null)}><ArrowLeft/>返回提示词列表</Button> : <>
          <Input aria-label="搜索提示词" placeholder="搜索提示词" type="search" maxLength={200} value={search}
            onChange={event => { setSearch(event.target.value); resetPage(); }}/>
          <Button asChild><a href={promptHref('new')} target="_blank" rel="noopener noreferrer" onClick={() => setCreating(true)}><Plus/>新建提示词</a></Button>
        </>}
      </div>
      <div className="prompt-picker-scroll" key={selected?.id ?? pagination.page + '/' + pagination.pageSize}>
        {selected && snapshot ? <div className="prompt-picker-preview">
          <h3>{selected.name}</h3>
          <pre className="prompt-preview">{snapshot.renderedPrompt}</pre>
          {currentValue && <div className="prompt-insert-modes" role="group" aria-label="插入方式">
            <Button aria-pressed={mode !== 'replace'} onClick={() => setMode(system ? 'append' : 'insert')}>
              {system ? '追加到末尾' : '插入到光标位置'}
            </Button>
            <Button aria-pressed={mode === 'replace'} onClick={() => setMode('replace')}>
              {system ? '替换当前系统提示词' : '替换当前内容'}
            </Button>
          </div>}
        </div> : query.isError ? (
          <StudioQueryError error={query.error} retry={() => query.refetch()} busy={query.isFetching}/>
        ) : query.isPending ? (
          <div className="prompt-picker-skeleton" role="status" aria-label="正在加载提示词">{[1,2,3].map(item => <span key={item}/>)}</div>
        ) : query.data.items.length ? (
          <div className="prompt-picker-list">{query.data.items.map(template => (
            <button type="button" key={template.id} className="prompt-picker-item" onClick={() => setSelected(template)}>
              <span><strong>{template.name}</strong><small>{template.description || template.content.slice(0, 100)}</small></span>
              <span className="prompt-picker-meta">{formatDate(template.updatedAt)}</span><ChevronRight/>
            </button>
          ))}</div>
        ) : <p className="prompt-picker-empty">{search ? '没有找到符合条件的提示词' : '还没有提示词'}</p>}
      </div>
      <div>
        {!selected && !query.isError && <DirectoryPagination {...pagination}/>}
        <footer className="prompt-dialog-footer">
          <Button onClick={() => onOpenChange(false)}>取消</Button>
          <Button variant="default" disabled={!selected} onClick={apply}>确认插入</Button>
        </footer>
      </div>
    </DialogContent>
  </Dialog>;
}
