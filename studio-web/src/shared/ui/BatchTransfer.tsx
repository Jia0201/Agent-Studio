import { useEffect, useRef, useState } from 'react';
import { Download, Upload, X } from 'lucide-react';
import { errorText } from '../api/client';
import { exportBatch, maxBatchItems, parseBatch } from '../lib/batchTransfer';
import { defaultPageSize, DirectoryPagination } from './DirectoryPagination';
import { Button, Dialog, DialogContent, DialogDescription, DialogTitle, ErrorMessage } from './primitives';
import './batch-transfer.css';

type Named = { name: string };
type Row = Named & { id: string };
type TransferProps<Item extends Row, Draft extends Named> = {
  kind: string;
  label: string;
  items: readonly Item[];
  disabled?: boolean;
  page?: number;
  pageSize?: number;
  total?: number;
  loadPage?: (page: number, size: number, signal: AbortSignal) => Promise<readonly Item[]>;
  exportItem?: (item: Item, signal: AbortSignal) => Promise<unknown>;
  exportSelection?: (items: Item[], signal: AbortSignal, progress: (completed: number) => void) => Promise<void>;
  parseItem?: (raw: unknown) => Draft;
  importItem?: (draft: Draft) => Promise<unknown>;
  importHint?: string;
  onImported?: () => unknown;
};

export function BatchTransfer<Item extends Row, Draft extends Named>(props: TransferProps<Item, Draft>) {
  const [mode, setMode] = useState<'import' | 'export'>();
  return <>
    {props.parseItem && props.importItem &&
      <Button variant="ghost" aria-label={'批量导入 ' + props.label} disabled={props.disabled}
        onClick={() => setMode('import')}><Upload />导入</Button>}
    <Button variant="ghost" aria-label={'批量导出 ' + props.label} disabled={props.disabled || !props.items.length}
      onClick={() => setMode('export')}><Download />批量导出</Button>
    {mode && <TransferPanel {...props} importing={mode === 'import'} close={() => setMode(undefined)} />}
  </>;
}

function TransferPanel<Item extends Row, Draft extends Named>(props: TransferProps<Item, Draft> & {
  importing: boolean; close: () => void;
}) {
  const { kind, label, importing, close, loadPage, parseItem, importItem, exportSelection, exportItem } = props;
  const [page, setPage] = useState(importing ? 1 : props.page ?? 1);
  const [size, setSize] = useState<number>(importing ? defaultPageSize : props.pageSize ?? defaultPageSize);
  const [rows, setRows] = useState<readonly Item[]>(props.items);
  const [drafts, setDrafts] = useState<Draft[]>([]);
  const [selected, setSelected] = useState(new Map<string, Item | Draft>());
  const [busy, setBusy] = useState(false);
  const [progress, setProgress] = useState(0);
  const [result, setResult] = useState('');
  const [error, setError] = useState('');
  const task = useRef<AbortController | null>(null);
  const input = useRef<HTMLInputElement>(null);
  useEffect(() => () => task.current?.abort(), []);

  const offset = (page - 1) * size;
  const visible: [string, Item | Draft][] = importing
    ? drafts.slice(offset, offset + size).map((draft, index) => [String(offset + index), draft])
    : rows.map(item => [item.id, item]);
  const all = visible.length > 0 && visible.every(([key]) => selected.has(key));
  const total = importing ? drafts.length : props.total ?? props.items.length;

  function toggle(entries: typeof visible, checked: boolean) {
    const next = new Map(selected);
    for (const [key, value] of entries) {
      if (checked) next.set(key, value);
      else next.delete(key);
    }
    if (next.size > maxBatchItems) { setError(`一次最多${importing ? '导入' : '导出'} ${maxBatchItems} 项，请分批选择。`); return; }
    setError('');
    setSelected(next);
  }

  async function run(operation: (signal: AbortSignal) => Promise<void>) {
    if (task.current) return;
    const controller = new AbortController();
    task.current = controller;
    setBusy(true);
    setError('');
    setProgress(0);
    try {
      await operation(controller.signal);
    } catch (cause) {
      if (!controller.signal.aborted) setError(errorText(cause));
    } finally {
      task.current = null;
      if (!controller.signal.aborted) setBusy(false);
    }
  }

  function jump(next: number, nextSize = size) {
    void run(async signal => {
      if (!importing && loadPage) {
        const items = await loadPage(next, nextSize, signal);
        signal.throwIfAborted();
        setRows(items);
      }
      setPage(next);
      setSize(nextSize);
    });
  }

  function read(files: File[]) {
    if (!parseItem || !files.length) return;
    setDrafts([]);
    setSelected(new Map());
    void run(async signal => {
      const values = await parseBatch(kind, files, parseItem);
      signal.throwIfAborted();
      setDrafts(values);
      setSelected(new Map(values.map((value, index) => [String(index), value])));
      setPage(1);
    });
  }

  async function submit(signal: AbortSignal) {
    if (!importing) {
      const items = [...selected.values()] as Item[];
      if (exportSelection) await exportSelection(items, signal, setProgress);
      else if (exportItem) await exportBatch(kind, items, exportItem, signal, setProgress);
      if (!signal.aborted) close();
      return;
    }
    if (!importItem) return;
    let completed = 0;
    try {
      for (const draft of selected.values()) {
        signal.throwIfAborted();
        await importItem(draft as Draft);
        setProgress(++completed);
      }
      setResult(`已导入 ${completed} 份草稿`);
    } catch (cause) {
      if (signal.aborted) return;
      const failed = [...selected.values()][completed];
      setResult(`已确认 ${completed} / ${selected.size} 项。已在「${failed.name}」停止，请先核对列表。`);
      setError(errorText(cause));
    }
    if (!signal.aborted) await props.onImported?.();
  }

  const locked = busy || !!result;
  const title = (importing ? '批量导入 ' : '批量导出 ') + label;
  return <Dialog open onOpenChange={open => { if (!open && !busy) close(); }}>
    <DialogContent className="batch-panel">
      <header>
        <DialogTitle>{title}</DialogTitle>
        <Button variant="ghost" size="icon" aria-label="关闭" disabled={busy} onClick={close}><X /></Button>
      </header>
      <DialogDescription>
        {importing ? '导入为新草稿，不覆盖现有资源。' + (props.importHint ?? '')
          : '勾选要导出的' + label + '，翻页后保留选择。'}
      </DialogDescription>
      {importing && !result && <>
        <input ref={input} type="file" hidden multiple accept=".json,application/json"
          aria-label={'选择 ' + label + ' 文件'} onChange={event => {
            read(Array.from(event.target.files ?? []));
            event.target.value = '';
          }} />
        <Button className="batch-browse" disabled={busy} onClick={() => input.current?.click()}>
          <Upload />{drafts.length ? '重新选择' : '选择 JSON 文件'}<small>可多选，合计不超过 32 MB</small>
        </Button>
      </>}
      {!result && total > 0 && <>
        <div className="batch-count">
          <label><input type="checkbox" checked={all} disabled={busy || !visible.length}
            onChange={() => toggle(visible, !all)} />全选本页</label>
          <span aria-live="polite">已选 {selected.size} 项</span>
        </div>
        <div className="batch-rows" key={page + '-' + size}>
          {visible.map(([key, row]) => (
            <label key={key}>
              <input type="checkbox" disabled={busy} checked={selected.has(key)}
                onChange={event => toggle([[key, row]], event.target.checked)} />
              <span title={row.name}>{row.name}</span>
            </label>
          ))}
        </div>
        {(importing || loadPage) && total > defaultPageSize &&
          <DirectoryPagination label={title} page={page} pageSize={size} total={total}
            loading={busy} onPage={next => jump(next)} onPageSize={value => jump(1, value)} />}
      </>}
      {result && <p role="status" className="batch-result">{result}</p>}
      <ErrorMessage message={error} />
      <footer>
        {result ? <Button variant="default" disabled={busy} onClick={close}>完成</Button> : <>
          <Button disabled={busy} onClick={close}>取消</Button>
          <Button variant="default" loading={busy} loadingLabel={progress ? `${progress} / ${selected.size}` : '处理中…'}
            disabled={locked || !selected.size} onClick={() => void run(submit)}>
            {importing ? '确认导入' : '确认导出'}
          </Button>
        </>}
      </footer>
    </DialogContent>
  </Dialog>;
}
