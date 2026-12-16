import { useEffect, useRef, useState } from 'react';
import {
  checkSessionSelection, sessionFileAccept, sessionFileInput, sessionFiles,
  type SessionFile, type SessionFileAccess, type SessionFileInput,
} from '@agent-studio/contracts/legacy/agent/sandbox';
import type { ChannelClient } from '@/lib/channel';
import './session-files.css';

type Selection = {files: File[]; payload: SessionFileInput};
const size = (bytes: number) => bytes < 1024 ? bytes + ' B' : Math.ceil(bytes / 1024) + ' KiB';

export function useChannelFiles(client: ChannelClient, expired: boolean, fail: (cause: unknown) => void) {
  const [access, setAccess] = useState<SessionFileAccess>();
  const [selection, setSelection] = useState<Selection>();
  const [reading, setReading] = useState(false);
  const epoch = useRef(0);
  const clear = () => { epoch.current++; setSelection(undefined); setReading(false); };
  useEffect(() => {
    if (expired) { clear(); setAccess(undefined); return; }
    const abort = new AbortController();
    void client.fileAccess(abort.signal).then(result => {
      if (!abort.signal.aborted) setAccess(result);
    }).catch(cause => {
      if (!abort.signal.aborted && !client.authenticated) fail(cause);
    });
    return () => { abort.abort(); epoch.current++; };
  }, [client, expired]);
  const enabled = access?.enabled === true && !expired;
  const scriptFiles = access?.scriptFiles === true;
  const replace = async (files: File[]) => {
    if (!enabled || reading) return;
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
  const payload: SessionFileInput = enabled ? selection?.payload ?? {fileAccess: true} : {};
  return {enabled, scriptFiles, payload, files: selection?.files ?? [], replace, clear, reading};
}

type Props = {draft: ReturnType<typeof useChannelFiles>; disabled: boolean};
export function ChannelFilePicker({draft, disabled}: Props) {
  const input = useRef<HTMLInputElement>(null);
  if (!draft.enabled) return null;
  return <>
    <input type="file" hidden multiple ref={input} accept={sessionFileAccept(draft.scriptFiles)}
      disabled={disabled} aria-label="选择本轮附件" onChange={event => {
        const selected = Array.from(event.currentTarget.files ?? []);
        event.currentTarget.value = '';
        if (selected.length) void draft.replace([...draft.files, ...selected]);
      }}/>
    <button className="channel-picker" type="button" aria-label="添加附件"
      disabled={disabled || draft.files.length === 8} onClick={() => input.current?.click()}>
      <svg aria-hidden="true" width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.75" strokeLinecap="round">
        <path d="M19 11 11 19a5 5 0 0 1-7-7l9-9a3.5 3.5 0 0 1 5 5l-9 9a2 2 0 0 1-3-3l8-8"/>
      </svg>
    </button>
  </>;
}

export function ChannelFileNotice({draft, disabled}: Props) {
  if (!draft.enabled) return null;
  return <div className="channel-file-notice">
    {!!draft.files.length && <div className="channel-files">{draft.files.map((file, i) =>
      <button key={file.name} aria-label={'移除附件 ' + file.name} disabled={disabled}
        onClick={() => void draft.replace(draft.files.filter((_, index) => index !== i))} type="button">
        <bdi>{file.name}</bdi><small>{size(file.size)}</small> ×
      </button>)}</div>}
    仅本轮可读写文件。{draft.files.length ? '图片、PDF 和读取的文本' : '读取的文本'}{draft.scriptFiles ? '及获批脚本输出' : ''}会发送给当前模型。
    {!!draft.files.length && <>Office、ZIP 和 BIN 需已授权的文件工具。{draft.scriptFiles && '脚本仅在一次性沙箱内执行。'}最多 8 个，单个 1 MiB，合计 2 MiB。</>}
    {draft.reading && <span role="status">正在读取文件…</span>}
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
  return <div className="channel-files" role="group" aria-label={generated ? '生成文件' : '已提交附件'}>
    {items.map(file => <button key={file.id} type="button" disabled={!!loading}
      aria-label={'下载' + (generated ? '生成文件 ' : '附件 ') + file.name}
      onClick={() => void download(file)}>
      <bdi>{file.name}</bdi><small>{size(file.size)}</small>{loading === file.id ? '下载中…' : '下载'}
    </button>)}
  </div>;
}
