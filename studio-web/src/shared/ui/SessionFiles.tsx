import { useEffect, useRef, useState } from 'react';
import { Download, FileText, Paperclip, X } from 'lucide-react';
import {
  checkSessionSelection, sessionFileAccept, sessionFileInput, sessionFilePath, sessionFiles, verifiedSessionFile,
  type SessionFile, type SessionFileAccess, type SessionFileInput,
} from '@agent-studio/contracts/legacy/agent/sandbox';
import { api, apiResponse, errorText } from '@/shared/api/client';
import './session-files.css';

type Selection = {scope: string; files: File[]; payload: SessionFileInput; error?: string; reading?: boolean};
type FileCapability = SessionFileAccess & {managed?: boolean};

/** Keep local bytes out of query caches, history, URLs and session changes. */
export function useSessionFiles(scope: string | null, noScripts = false, managed = false, deploymentId?: string | null) {
  const [permission, setPermission] = useState<{scope: string; access: FileCapability}>();
  const [selection, setSelection] = useState<Selection>();
  // Legacy gateways advertise global capabilities. Managed sessions additionally require an
  // explicit opt-in, rechecked when the user, workspace, application version or session changes.
  const accessScope = !scope ? null : managed || deploymentId ? scope : 'gateway';
  const capabilityPath = deploymentId
    ? '/agent-deployments/' + encodeURIComponent(deploymentId) + '/agent-session-files'
    : '/agent-session-files';
  const epoch = useRef(0);
  const clear = () => { epoch.current++; setSelection(undefined); };
  // A delayed acknowledgement must not clear the next selection or another session.
  const submittedEpoch = epoch.current;
  const clearSubmitted = () => { if (epoch.current === submittedEpoch) clear(); };
  useEffect(() => {
    setPermission(undefined);
    if (!accessScope) return;
    const controller = new AbortController();
    void api<FileCapability>(capabilityPath, {
      signal: controller.signal, cache: 'no-store', redirect: 'error',
    }).then(data => {
      if (!controller.signal.aborted) setPermission({scope: accessScope, access: data});
    }).catch(() => { if (!controller.signal.aborted) setPermission(undefined); });
    return () => controller.abort();
  }, [accessScope, capabilityPath]);
  useEffect(() => { clear(); return () => { epoch.current++; }; }, [scope, noScripts, managed]);

  const access = permission?.scope === accessScope ? permission?.access : undefined;
  const enabled = !!scope && access?.enabled === true && (!managed || access.managed === true);
  const scriptFiles = enabled && !noScripts && access?.scriptFiles === true;
  const selected = enabled && selection?.scope === scope ? selection : undefined;
  const files = selected?.files ?? [];
  const payload: SessionFileInput = selected?.payload ?? (enabled ? {fileAccess: true} : {});
  const replace = async (next: File[]) => {
    if (!enabled || !scope) return;
    const stamp = ++epoch.current;
    try {
      checkSessionSelection(next, scriptFiles);
      setSelection({scope, files: next, payload: {}, reading: true});
      const input = await sessionFileInput(next, {enabled, scriptFiles});
      if (stamp === epoch.current) setSelection({scope, files: next, payload: input});
    } catch (cause) {
      if (stamp === epoch.current) setSelection({scope, files, payload, error: errorText(cause)});
    }
  };
  return {enabled, scriptFiles, files, payload, clear, clearSubmitted, replace, error: selected?.error, reading: !!selected?.reading,
    managedDebug: managed && !!scope};
}

export type SessionFileDraft = ReturnType<typeof useSessionFiles>;
const sizeLabel = (bytes: number) => bytes < 1024 ? bytes + ' B' : Math.ceil(bytes / 1024) + ' KiB';

export function SessionFilePicker({draft, disabled}: {draft?: SessionFileDraft; disabled?: boolean}) {
  const input = useRef<HTMLInputElement>(null);
  if (!draft?.enabled) return null;
  const accept = sessionFileAccept(draft.scriptFiles);
  return <>
    <input type="file" hidden multiple ref={input} accept={accept} aria-label="选择本轮附件"
      disabled={disabled || draft.reading} onChange={event => {
        const added = Array.from(event.target.files ?? []);
        event.target.value = '';
        if (added.length) void draft.replace([...draft.files, ...added]);
      }}/>
    <button type="button" className="session-file-picker" aria-label="添加附件"
      title={'本轮最多 8 个文件，单个 1 MiB，合计 2 MiB。支持 ' + accept}
      disabled={disabled || draft.reading || draft.files.length >= 8}
      onClick={() => input.current?.click()}><Paperclip aria-hidden="true"/>附件</button>
  </>;
}

export function SessionFileNotice({draft, disabled, showGuidance = true}: {
  draft?: SessionFileDraft; disabled?: boolean; showGuidance?: boolean;
}) {
  if (!draft?.enabled) return null;
  if (!showGuidance && !draft.files.length && !draft.reading && !draft.error) return null;
  return <section className="session-file-notice" aria-label="本轮文件权限">
    {!!draft.files.length && <div className="session-file-list">{draft.files.map((file, i) =>
      <button type="button" className="session-file-chip" key={file.name} title={file.name}
        aria-label={'移除附件 ' + file.name} disabled={disabled || draft.reading}
        onClick={() => void draft.replace(draft.files.filter((_, index) => i !== index))}>
        <FileText/><bdi>{file.name}</bdi><small>{sizeLabel(file.size)}</small><X/>
      </button>)}</div>}
    {showGuidance && <span>附件仅本轮授权。{draft.scriptFiles && '启用会话工作区后，脚本和保存的文件可跨轮使用，闲置 7 天后清理。'}{draft.files.length ? '图片、PDF 和读取的文本' : '读取的文本'}{draft.scriptFiles ? '及脚本输出' : ''}会发送给当前模型。</span>}
    {showGuidance && !!draft.files.length && <span> Office、ZIP 和 BIN 需已授权的文件工具。{draft.scriptFiles && '脚本仅在一次性沙箱内执行。'}最多 8 个，单个 1 MiB，合计 2 MiB。</span>}
    {draft.reading && <span role="status"> 正在读取文件…</span>}
    {draft.error && <span role="alert">{draft.error}</span>}
  </section>;
}

export function SessionDownloads({sessionId, runId, files, generated = false}: {
  sessionId?: string; runId?: string | null; files?: unknown; generated?: boolean;
}) {
  const [loading, setLoading] = useState('');
  const [error, setError] = useState('');
  const request = useRef<AbortController | null>(null);
  useEffect(() => () => request.current?.abort(), [sessionId, runId]);
  const items = sessionFiles(files);
  if (!sessionId || !runId || !items.length) return null;
  async function download(file: SessionFile) {
    if (!sessionId || !runId || request.current) return;
    const controller = new AbortController();
    request.current = controller;
    setLoading(file.id);
    setError('');
    try {
      const response = await apiResponse(sessionFilePath(sessionId, runId, file.id), {
        cache: 'no-store', redirect: 'error', signal: controller.signal,
      });
      const blob = await verifiedSessionFile(response, file);
      if (controller.signal.aborted) return;
      const url = URL.createObjectURL(blob);
      const link = document.createElement('a');
      link.href = url;
      link.download = file.name;
      link.click();
      setTimeout(() => URL.revokeObjectURL(url), 1000);
    } catch (cause) {
      if (!controller.signal.aborted) setError('文件下载失败。' + errorText(cause));
    } finally {
      request.current = null;
      setLoading('');
    }
  }
  return <div className="session-file-downloads">
    <div className="session-file-list" role="group" aria-label={generated ? '生成文件' : '已提交附件'}>
      {items.map(file => <button key={file.id} className="session-file-chip" type="button" title={file.name}
        aria-label={'下载' + (generated ? '生成文件 ' : '附件 ') + file.name}
        disabled={!!loading} onClick={() => void download(file)}>
        <FileText/><bdi>{file.name}</bdi><small>{loading === file.id ? '下载中…' : sizeLabel(file.size)}</small><Download/>
      </button>)}
    </div>
    {error && <span role="alert">{error}</span>}
  </div>;
}
