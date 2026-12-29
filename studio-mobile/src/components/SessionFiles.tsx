import { useEffect, useId, useRef, useState } from 'react';
import {
  checkSessionSelection, sessionFileAccept, sessionFileInput, sessionFiles,
  type SessionFile, type SessionFileAccess, type SessionFileInput,
} from '@agent-studio/contracts/legacy/agent/sandbox';
import type { ChannelClient } from '@/lib/channel';
import './session-files.css';

type Selection = {files: File[]; payload: SessionFileInput};
const size = (bytes: number) => bytes < 1024 ? bytes + ' B' : Math.ceil(bytes / 1024) + ' KiB';

export function useChannelFiles(client: ChannelClient, disabled: boolean, fail: (cause: unknown) => void) {
  const [access, setAccess] = useState<SessionFileAccess>();
  const [accessFailed, setAccessFailed] = useState(false);
  const [selection, setSelection] = useState<Selection>();
  const [reading, setReading] = useState(false);
  const epoch = useRef(0);
  const clear = () => { epoch.current++; setSelection(undefined); setReading(false); };
  const request = useRef<AbortController | null>(null);
  useEffect(() => {
    if (disabled) { clear(); setAccess(undefined); setAccessFailed(false); }
    return () => { request.current?.abort(); request.current = null; epoch.current++; };
  }, [client, disabled]);

  // File tools are a per-turn choice. Text-only previews never need this request.
  function prepare() {
    if (disabled || access || request.current) return;
    setAccessFailed(false);
    const abort = new AbortController();
    request.current = abort;
    void client.fileAccess(abort.signal).then(result => {
      if (abort.signal.aborted) return;
      setAccess(result);
      if (!result.enabled) fail(new Error('当前会话不支持附件。'));
    }).catch(cause => {
      if (abort.signal.aborted) return;
      if (client.authenticated) setAccessFailed(true);
      else fail(cause);
    }).finally(() => {
      if (request.current === abort) request.current = null;
    });
  }
  const enabled = disabled ? false : access?.enabled;
  function generate() {
    if (enabled && !reading && !selection?.files.length)
      setSelection({files: [], payload: {fileAccess: true}});
  }
  const scriptFiles = access?.scriptFiles === true;
  const replace = async (files: File[]) => {
    if (!enabled || reading) return;
    if (!files.length) return clear();
    const stamp = ++epoch.current;
    setReading(true);
    try {
      checkSessionSelection(files, scriptFiles);
      const payload = await sessionFileInput(files, access);
      if (stamp === epoch.current) setSelection({files, payload});
    } catch (cause) {
      if (stamp === epoch.current) fail(cause);
    } finally {
      if (stamp === epoch.current) setReading(false);
    }
  };
  const payload: SessionFileInput = enabled ? selection?.payload ?? {} : {};
  return {enabled, accessFailed, prepare, generate, scriptFiles, payload, files: enabled ? selection?.files ?? [] : [], replace, clear, reading};
}

type Props = {draft: ReturnType<typeof useChannelFiles>; disabled: boolean};
export function ChannelFilePicker({draft, disabled}: Props) {
  const input = useRef<HTMLInputElement>(null);
  const menu = useRef<HTMLDivElement>(null);
  const id = useId();
  useEffect(() => { if (disabled) menu.current?.hidePopover?.(); }, [disabled]);
  if (draft.enabled === false) return null;
  const guidance = '本轮最多 8 个附件，单个 1 MiB，合计 2 MiB。图片、PDF 和读取的文本会发送给模型。'
    + (draft.scriptFiles ? '启用会话工作区后，脚本和保存的文件可跨轮使用，闲置 7 天后清理。获批脚本输出会发送给模型。' : '');
  return <>
    {draft.enabled && <input type="file" hidden multiple ref={input} accept={sessionFileAccept(draft.scriptFiles)}
      disabled={disabled} aria-label="选择本轮附件" onChange={event => {
        const selected = Array.from(event.currentTarget.files ?? []);
        event.currentTarget.value = '';
        if (selected.length) void draft.replace([...draft.files, ...selected]);
      }}/>}
    <button className="channel-picker" type="button" aria-label="添加附件" title="附件和文件" popoverTarget={id}
      disabled={disabled || draft.files.length === 8} onClick={draft.prepare}>
      <svg aria-hidden="true" width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.75" strokeLinecap="round">
        <path d="M19 11 11 19a5 5 0 0 1-7-7l9-9a3.5 3.5 0 0 1 5 5l-9 9a2 2 0 0 1-3-3l8-8"/>
      </svg>
    </button>
    <div ref={menu} id={id} className="file-options" popover="auto" role="group" aria-label="本轮文件">
      {draft.accessFailed ? <button type="button" onClick={draft.prepare}>重新加载文件选项</button>
        : !draft.enabled ? <span role="status">正在读取…</span> : <>
        <button type="button" title={guidance} disabled={disabled}
          onClick={() => { menu.current?.hidePopover?.(); input.current?.click(); }}>上传附件</button>
        {!draft.files.length && <button type="button" disabled={disabled}
          onClick={() => { menu.current?.hidePopover?.(); draft.generate(); }}>本轮生成文件</button>}
      </>}
    </div>
  </>;
}

export function ChannelFileNotice({draft, disabled}: Props) {
  if (!draft.enabled || (!draft.payload.fileAccess && !draft.files.length && !draft.reading)) return null;
  return <div className="channel-file-notice">
    {!draft.files.length && draft.payload.fileAccess && <div className="channel-files">
      <button type="button" disabled={disabled} aria-label="取消本轮生成文件" onClick={draft.clear}>本轮生成文件 ×</button>
    </div>}
    {!!draft.files.length && <div className="channel-files">{draft.files.map((file, i) =>
      <button key={file.name} aria-label={'移除附件 ' + file.name} disabled={disabled}
        onClick={() => void draft.replace(draft.files.filter((_, index) => index !== i))} type="button">
        <bdi>{file.name}</bdi><small>{size(file.size)}</small> ×
      </button>)}</div>}
    {draft.reading && <span role="status">正在读取文件…</span>}
  </div>;
}

export function OutgoingMessage({input, files}: {input: string; files: Pick<File, 'name' | 'size'>[]}) {
  return <article className="turn">
    <div className="user-message">{input}</div>
    <PendingFiles files={files}/>
  </article>;
}

export function PendingFiles({files}: {files: Pick<File, 'name'|'size'>[]}) {
  if (!files.length) return null;
  return <div className="channel-files sent-files" role="group" aria-label="本轮附件">
    {files.map(file => <span className="file-chip" key={file.name}>
      <bdi>{file.name}</bdi><small>{size(file.size)}</small>
    </span>)}
  </div>;
}

export function ChannelDownloads({client, sessionId, runId, files, generated, fail}: {
  client: ChannelClient; sessionId: string; runId: string; files?: SessionFile[];
  generated?: boolean; fail: (cause: unknown) => void;
}) {
  const [loading, setLoading] = useState('');
  const current = useRef<AbortController | null>(null);
  useEffect(() => () => current.current?.abort(), [sessionId, runId]);
  const items = sessionFiles(files);
  if (!items.length) return null;
  async function download(file: SessionFile) {
    if (current.current) return;
    const abort = new AbortController();
    current.current = abort;
    setLoading(file.id);
    try {
      const result = await client.download(sessionId, runId, file, abort.signal);
      if (abort.signal.aborted || !client.authenticated) return;
      const link = document.createElement('a');
      const url = URL.createObjectURL(result);
      link.href = url;
      link.download = file.name;
      link.click();
      setTimeout(() => URL.revokeObjectURL(url), 1000);
    } catch (cause) {
      if (!abort.signal.aborted) fail(cause);
    } finally {
      current.current = null;
      setLoading('');
    }
  }
  return <div className={generated ? 'channel-files' : 'channel-files sent-files'} role="group" aria-label={generated ? '生成文件' : '已提交附件'}>
    {items.map(file => <button key={file.id} type="button" disabled={!!loading}
      aria-label={'下载' + (generated ? '生成文件 ' : '附件 ') + file.name}
      onClick={() => void download(file)}>
      <bdi>{file.name}</bdi><small>{size(file.size)}</small>{loading === file.id ? '下载中…' : '下载'}
    </button>)}
  </div>;
}
