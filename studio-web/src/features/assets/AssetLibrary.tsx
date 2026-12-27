import { defaultPageSize, DirectoryPagination } from '@/shared/ui/DirectoryPagination';
import { useCallback, useEffect, useRef, useState } from 'react';
import {
  ArrowLeft, Download, FileAudio, FileImage,
  History, Image as ImageIcon, ScanText, Trash2, X,
} from 'lucide-react';
import { errorText, formatDate, type Deployment } from '@/shared/api/client';
import {
  ActionStatus, Button, Dialog, DialogContent, DialogDescription, DialogTitle,
  ErrorMessage, RefreshButton, Select, StudioQueryError, Textarea,
} from '@/shared/ui';
import { useEditorGuard } from '@/features/studio/useNavigationGuard';
import {
  analyze, cancelAnalysis, contentUrl, history, listAssets, removeAsset,
  type Analysis, type Asset, type Mode, type Part,
} from './service';
import './assets.css';

const modes = { ocr: '本地 OCR', vision: '视觉问答', both: '同时识别' } as const;
const statuses = {
  running: '识别中', succeeded: '已完成', cancelled: '已取消', failed: '识别失败', unknown: '结果待确认',
};
const imageLimit = 32 * 1024 * 1024;
const isImage = (asset: Asset) => asset.mime.startsWith('image/');
const isRunning = (record: Analysis) => [record.ocr, record.vision].some(part => part?.status === 'running');

function metadata(asset: Asset) {
  const size = asset.size < 1024 * 1024
    ? Math.ceil(asset.size / 1024) + ' KiB'
    : (asset.size / (1024 * 1024)).toFixed(1) + ' MiB';
  return [asset.mime.split('/')[1]?.toUpperCase(), size, asset.width && asset.height
    ? asset.width + ' × ' + asset.height : null].filter(Boolean).join(' · ');
}

// Keep private history in the mounted dialog only. Discard late reads after switching files.
function useRead<T>(read: (signal: AbortSignal) => Promise<T>) {
  const [data, setData] = useState<T>();
  const [error, setError] = useState('');
  const [revision, setRevision] = useState(0);
  useEffect(() => {
    const request = new AbortController();
    setData(undefined);
    setError('');
    read(request.signal).then(
      value => { if (!request.signal.aborted) setData(value); },
      cause => { if (!request.signal.aborted) setError(errorText(cause)); },
    );
    return () => request.abort();
  }, [read, revision]);
  return { data, error, refresh: () => setRevision(value => value + 1) };
}

function ResultPart({ label, part }: { label: string; part: Part }) {
  return <section className="asset-part">
    <h4>{label}<span data-status={part.status}>{statuses[part.status]}</span></h4>
    {part.text && <p>{part.text}</p>}
    {part.status === 'succeeded' && !part.text && <small>未识别到文字</small>}
    {part.status === 'unknown' && <small>请先核对识别历史，避免重复提交。</small>}
    <ErrorMessage message={part.error}/>
  </section>;
}

function Result({ record }: { record: Analysis }) {
  return <div className="asset-result-body">
    {record.model && <small>视觉模型 · {record.model}</small>}
    {record.prompt && <p>{record.prompt}</p>}
    {record.ocr && <ResultPart label="本地 OCR" part={record.ocr}/>}
    {record.vision && <ResultPart label="视觉问答" part={record.vision}/>}
  </div>;
}

function AnalysisHistory({ asset }: { asset: Asset }) {
  const { data, error, refresh } = useRead(useCallback((signal) => history(asset, signal), [asset]));
  const [pending, setPending] = useState('');
  const [failure, setFailure] = useState('');
  async function cancel(requestId: string) {
    if (pending) return;
    setPending(requestId);
    setFailure('');
    try {
      await cancelAnalysis(asset, requestId);
      refresh();
    } catch (cause) {
      setFailure(errorText(cause) + ' 请核对识别状态。');
    } finally {
      setPending('');
    }
  }
  return <section className="asset-history" aria-label="识别历史">
    <div className="asset-bar">
      <h3>最近 20 次识别</h3>
    </div>
    <ActionStatus active={!data && !error} label="正在读取识别历史…"/>
    {(error || failure) && <StudioQueryError error={error || failure} busy={!!pending}
      retry={() => { setFailure(''); refresh(); }}/>}
    {!failure && data?.some(entry => isRunning(entry) || [entry.ocr, entry.vision].some(part => part?.status === 'unknown')) &&
      <Button variant="ghost" size="sm" disabled={!!pending} onClick={refresh}>核对识别状态</Button>}
    {data?.length === 0 && <p className="asset-hint">暂无识别记录</p>}
    {data?.slice(0, 20).map(entry => <details key={entry.requestId} open={isRunning(entry) || undefined}>
      <summary>{modes[entry.mode]} · {formatDate(entry.createdAt)}</summary>
      <Result record={entry}/>
      {isRunning(entry) && <Button size="sm" loading={pending === entry.requestId}
        disabled={!!pending} onClick={() => void cancel(entry.requestId)}>取消识别</Button>}
    </details>)}
  </section>;
}

type EditorProps = {
  asset: Asset;
  models: Deployment[];
  onBusy: (busy: boolean) => void;
  onDirty: (dirty: boolean) => void;
};

function ImageAnalysis({ asset, models, onBusy, onDirty }: EditorProps) {
  const [mode, setMode] = useState<Mode>('ocr');
  const [model, setModel] = useState('');
  const [prompt, setPrompt] = useState('');
  const [showHistory, setShowHistory] = useState(false);
  const [result, setResult] = useState<Analysis>();
  const [error, setError] = useState('');
  const [phase, setPhase] = useState<'idle' | 'running' | 'cancelling'>('idle');
  const active = useRef<AbortController | null>(null);
  const output = useRef<HTMLDivElement>(null);
  const busy = phase !== 'idle';
  const vision = mode !== 'ocr';
  const valid = !vision || (models.some(item => item.id === model) && !!prompt.trim() && prompt.length <= 4000);
  useEffect(() => () => {
    active.current?.abort();
    active.current = null;
  }, []);
  useEffect(() => {
    if (!busy && (result || error)) output.current?.scrollIntoView?.({ block: 'nearest' });
  }, [busy, result, error]);

  async function submit() {
    if (active.current || !valid || asset.size > imageLimit) return;
    const task = new AbortController();
    active.current = task;
    onBusy(true);
    setPhase('running');
    setResult(undefined);
    setError('');
    if (vision) onDirty(false);
    try {
      const options = vision ? { mode, deploymentId: model, prompt: prompt.trim() } : { mode };
      const record = await analyze(asset, options, task.signal, update => {
        if (active.current === task) setResult(update);
      });
      if (active.current === task) setResult(record);
    } catch (cause) {
      if (active.current !== task) return;
      setError(task.signal.aborted
        ? '已请求取消，请在识别历史中确认最终状态。'
        : errorText(cause) + ' 请先查看识别历史，确认状态后再决定是否重新提交。');
    } finally {
      if (active.current === task) {
        active.current = null;
        setPhase('idle');
        onBusy(false);
      }
    }
  }

  if (asset.size > imageLimit || (asset.width ?? 0) * (asset.height ?? 0) > 20_000_000) {
    return <p className="asset-hint">图片超过 {asset.size > imageLimit ? '32 MiB' : '2000 万像素'}，支持预览和下载，无法识别。</p>;
  }
  return <section className="asset-analysis" aria-label="图片识别">
    <div className="asset-bar">
      <h3>图片识别</h3>
      <Button variant="ghost" size="sm" disabled={busy} onClick={() => setShowHistory(!showHistory)}>
        {showHistory ? <><ArrowLeft/>返回识别</> : <><History/>识别历史</>}
      </Button>
    </div>
    {showHistory ? <AnalysisHistory asset={asset}/> : <>
      <div className="asset-modes" role="group" aria-label="识别方式">
        {(Object.keys(modes) as Mode[]).map(key => <button type="button" key={key}
          aria-pressed={mode === key} disabled={busy} onClick={() => {
            if (key !== mode) { setMode(key); setResult(undefined); setError(''); }
          }}>{modes[key]}</button>)}
      </div>
      {mode !== 'vision' && <p className="asset-hint">在本地服务器提取图片中的中文和英文。</p>}
      {vision && <>
        <Select aria-label="视觉模型" value={model} onValueChange={setModel} disabled={busy || !models.length}>
          <option value="" disabled>{models.length ? '请选择视觉模型' : '暂无可用的视觉模型'}</option>
          {models.map(item => <option key={item.id} value={item.id}>{item.name}</option>)}
        </Select>
        <Textarea aria-label="问题" rows={2} maxLength={4000} disabled={busy} value={prompt}
          placeholder="想了解图片中的哪些内容？" onChange={event => {
            setPrompt(event.target.value);
            onDirty(!!event.target.value.trim());
          }}/>
        <p className="asset-cost">图片和问题将发送给所选模型，可能产生费用。取消后仍可能计费。</p>
      </>}
      <div className="asset-bar">
        <span className="asset-hint">识别记录将保存在服务端。</span>
        {busy ? <Button loading={phase === 'cancelling'} loadingLabel="正在取消…" onClick={() => {
          setPhase('cancelling');
          active.current?.abort();
        }}>取消识别</Button> : <Button variant="default" disabled={!valid} onClick={() => void submit()}>
          <ScanText/>开始识别
        </Button>}
      </div>
      <ActionStatus active={phase === 'running'} label="正在识别图片…"/>
      {(error || result) && <div ref={output} aria-live="polite">
        <ErrorMessage message={error}/>
        {result && <Result record={result}/>}
      </div>}
    </>}
  </section>;
}

function Preview({ asset }: { asset: Asset }) {
  const [failed, setFailed] = useState(false);
  const [loaded, setLoaded] = useState(false);
  const url = contentUrl(asset);
  return <div className="asset-preview">
    <ActionStatus active={!loaded && !failed} label="正在加载预览…"/>
    {failed ? <p>暂时无法预览，可尝试下载文件。</p> : isImage(asset)
      ? <img src={url} alt={asset.name} onLoad={() => setLoaded(true)} onError={() => setFailed(true)}/>
      : <audio src={url} controls preload="metadata" aria-label={asset.name}
          onLoadedMetadata={() => setLoaded(true)} onError={() => setFailed(true)}/>}
  </div>;
}

type LibraryProps = { onClose: () => void; deployments: Deployment[] };

export function AssetLibrary({ onClose, deployments }: LibraryProps) {
  const [pageSize, setPageSize] = useState(defaultPageSize);
  const [pages, setPages] = useState<(string | null)[]>([null]);
  const [selected, setSelected] = useState<Asset>();
  const [confirmDelete, setConfirmDelete] = useState(false);
  const [deleting, setDeleting] = useState(false);
  const [busy, setBusy] = useState(false);
  const [dirty, setDirty] = useState(false);
  const [notice, setNotice] = useState('');
  const [failure, setFailure] = useState('');
  const deletion = useRef<AbortController | null>(null);
  const cursor = pages.at(-1) ?? null;
  const { data, error, refresh } = useRead(useCallback(signal => listAssets(cursor, signal, pageSize), [cursor, pageSize]));
  const items = data?.items.filter(asset => isImage(asset) || asset.mime.startsWith('audio/'));
  const locked = busy || deleting;
  const { requestLeave, guard } = useEditorGuard(dirty);
  const models = deployments.filter(item => item.available !== false && item.config.capabilities.vision
    && item.config.capabilities.operations.includes('chat'));
  useEffect(() => () => deletion.current?.abort(), []);

  function navigate(asset?: Asset, nextPages?: (string | null)[], nextSize?: number) {
    if (locked || (asset && asset.versionId === selected?.versionId)) return;
    requestLeave(() => {
      setDirty(false);
      setNotice('');
      setSelected(asset);
      if (nextPages) setPages(nextPages);
      if (nextSize) setPageSize(nextSize);
    });
  }

  async function remove() {
    if (!selected || deletion.current) return;
    const task = new AbortController();
    deletion.current = task;
    setDeleting(true);
    setFailure('');
    try {
      await removeAsset(selected, task.signal);
      if (task.signal.aborted) return;
      setConfirmDelete(false);
      setDirty(false);
      setSelected(undefined);
      setNotice('已删除附件，历史固定版本仍保留。');
      if (items?.length === 1 && pages.length > 1) setPages(pages.slice(0, -1));
      else refresh();
    } catch (cause) {
      if (!task.signal.aborted) setFailure(errorText(cause) + ' 请核对删除结果。');
    } finally {
      deletion.current = null;
      setDeleting(false);
    }
  }

  function close() {
    if (!deleting) requestLeave(onClose);
  }

  return <>
    <Dialog open onOpenChange={open => { if (!open) close(); }}>
      <DialogContent className="asset-library">
        <header className="asset-bar asset-header">
          <DialogTitle>我的附件</DialogTitle>
          <DialogDescription className="sr-only">查看自己的图片和音频，下载、删除附件或识别图片。</DialogDescription>
          <Button variant="ghost" size="icon" aria-label="关闭我的附件" disabled={deleting} onClick={close}><X/></Button>
        </header>
        <div className="asset-panes" data-selected={!!selected}>
          <section className="asset-list" aria-label="附件列表">
            <div className="asset-bar">
              <h3>图片与音频</h3>
            </div>
            <div className="asset-rows" key={pages.length + '/' + pageSize}>
              {notice && <p className="asset-hint" role="status">{notice}</p>}
              <ActionStatus active={!data && !error} label="正在读取附件…"/>
              {error && <StudioQueryError error={error} busy={locked} retry={refresh}/>}
              {items?.length === 0 && <p className="asset-hint">{pages.length > 1 || data?.nextCursor
                ? '本页没有图片或音频' : '暂无图片或音频附件'}</p>}
              {items?.map(asset => <button key={asset.versionId} type="button" className="asset-row"
                aria-pressed={asset.versionId === selected?.versionId} onClick={() => navigate(asset)} disabled={locked}>
                {isImage(asset) ? <FileImage/> : <FileAudio/>}
                <span><strong title={asset.name}>{asset.name}</strong><small>{metadata(asset)}</small>
                  <small>{formatDate(asset.createdAt)}</small></span>
              </button>)}
            </div>
            <DirectoryPagination label="附件" page={pages.length} pageSize={pageSize}
              hasNext={!!data?.nextCursor} loading={locked || (!data && !error)}
              onPage={next => {
                if (next < pages.length) navigate(undefined, pages.slice(0, -1));
                else if (data?.nextCursor) navigate(undefined, [...pages, data.nextCursor]);
              }}
              onPageSize={size => navigate(undefined, [null], size)}/>
          </section>
          {selected ? <section key={selected.versionId} className="asset-detail" aria-label="附件详情">
            <Button className="asset-back" variant="ghost" size="sm" disabled={locked}
              onClick={() => navigate()}><ArrowLeft/>返回列表</Button>
            <div className="asset-bar">
              <div className="asset-name"><h3>{selected.name}</h3><small>{metadata(selected)}</small></div>
              <div className="asset-actions">
                <Button asChild size="sm"><a href={contentUrl(selected, true)} download={selected.name}><Download/>下载</a></Button>
                <Button size="sm" variant="ghost" className="asset-danger" disabled={locked}
                  onClick={() => { setFailure(''); setConfirmDelete(true); }}><Trash2/>删除</Button>
              </div>
            </div>
            <Preview asset={selected}/>
            {isImage(selected) && <ImageAnalysis asset={selected} models={models} onBusy={setBusy} onDirty={setDirty}/>}
          </section> : <div className="asset-placeholder"><ImageIcon/><p>选择左侧附件查看预览</p></div>}
        </div>
      </DialogContent>
    </Dialog>
    {selected && confirmDelete && <Dialog open onOpenChange={open => { if (!open && !deleting) setConfirmDelete(false); }}>
      <DialogContent className="asset-confirm">
        <DialogTitle>删除附件？</DialogTitle>
        <DialogDescription>删除「{selected.name}」后，无法再从这里查看附件{isImage(selected) ? '和识别记录' : ''}。历史记录引用的固定版本仍会保留。</DialogDescription>
        <ErrorMessage message={failure}/>
        <div className="asset-actions">
          <Button disabled={deleting} onClick={() => setConfirmDelete(false)}>取消</Button>
          {failure && <RefreshButton label="核对结果" busy={deleting} onRefresh={() => requestLeave(() => {
            setConfirmDelete(false);
            setSelected(undefined);
            setDirty(false);
            setNotice('');
            refresh();
          })}/>}
          <Button className="asset-danger" loading={deleting} loadingLabel="正在删除…"
            onClick={() => void remove()}>确认删除</Button>
        </div>
      </DialogContent>
    </Dialog>}
    {guard}
  </>;
}
