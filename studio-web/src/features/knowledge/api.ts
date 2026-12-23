import { serviceUnavailable } from '@/shared/api/errorMessage';
import { useEffect, useRef, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { api, ApiError, type Actor } from '@/shared/api/client';
import { clientUuid } from '@/shared/lib/uuid';

export type Pin = { id: string; revision: string };
export type Base = Pin & {
  name: string; description: string; documentCount: number;
  updatedAt: number; canManage: boolean; visibility: 'tenant';
};
export type Doc = Pin & { name: string; folder: string; chunkCount: number; size: number; updatedAt: number };
export type Catalog = {
  items: Base[]; scripts: (Pin & {name: string})[]; sandboxEnabled: boolean;
};
export type Detail = {base: Base; documents: Doc[]};
export type Locator = {index: number; page: number; startLine: number; endLine: number; heading: string};
export type Chunk = Locator & {text: string};
export type Original = {document: Doc; chunks: Chunk[]};
export type Source = {baseId: string; documentId: string; revision: string; name: string; chunk: Locator};
export type Citation = Source & {number: number};
export type Result = {
  mode: 'text' | 'hybrid'; tookMs: number;
  hits: (Omit<Source,'baseId'> & {
    chunk: Chunk; score: number; bm25: number; similarity: number;
    lexicalRank: number; characterRank: number; exact: boolean;
  })[];
};

export const bases = '/knowledge-bases';
export const validId = (id: string) => /^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/.test(id);
export function basePath(id: string) {
  if (!validId(id)) throw new Error('知识库标识无效');
  return bases + '/' + id;
}
export function docPath(base: string, id: string) {
  if (!validId(id)) throw new Error('文档标识无效');
  return basePath(base) + '/documents/' + id;
}
export function locationLabel(chunk: Locator) {
  const line = chunk.startLine === chunk.endLine ? chunk.startLine : chunk.startLine + '–' + chunk.endLine;
  return (chunk.page ? '第 ' + chunk.page + ' 页 · ' : '') + '第 ' + line + ' 行';
}
export function useScopeKey() {
  const actor = useQueryClient().getQueryData<Actor>(['actor']);
  return ['knowledge', actor?.userId, actor?.workspaceId] as const;
}
export function useCatalog(poll = false) {
  return useQuery({
    queryKey: [...useScopeKey(), 'catalog'],
    queryFn: ({signal}) => api<Catalog>(bases, {signal}),
    retry: false, gcTime: 0, refetchInterval: poll ? 5000 : false,
  });
}
const errors: Record<string,string> = {
  KNOWLEDGE_NAME_CONFLICT: '知识库名称已存在，请换个名称。',
  KNOWLEDGE_FILE_CONFLICT: '此目录已有同名文档，请修改文件名或换个目录。',
  KNOWLEDGE_INVALID_PATH: '请用 / 分隔目录，不要以点、空格或斜杠开头或结尾。',
  KNOWLEDGE_FILE_EMPTY: '没有可提取的文字，请检查文件是否为空或为扫描件。',
  KNOWLEDGE_FILE_INVALID: '无法读取此文档，请核对文件格式与内容。',
  KNOWLEDGE_FILE_ENCRYPTED: '暂不支持加密文件。',
  KNOWLEDGE_FILE_UNSUPPORTED: '暂不支持此文件格式。',
  KNOWLEDGE_FILE_TOO_LARGE: '单份文档不能超过 50 MiB。',
  KNOWLEDGE_INDEX_LIMIT: '解析内容或知识库索引超出容量限制，请拆分文档或精简资料后再导入。',
  KNOWLEDGE_IMPORT_BUSY: '其他文档正在导入，请稍后再试。',
  KNOWLEDGE_QUERY_INVALID: '没有可检索的内容，请输入关键词或问题。',
  KNOWLEDGE_STORAGE_UNAVAILABLE: '文档存储暂不可用，请稍后重试。',
  KNOWLEDGE_OWNER_REQUIRED: '仅创建者和原工作空间管理员可以维护文档。',
  SKILL_VERSION_FORBIDDEN: '脚本版本已失效，请重新选择已获批脚本。',
  SKILL_EXECUTION_BUSY: '沙箱正在处理其他任务，请稍后再试。',
  SKILL_EXECUTION_MODE_NOT_AUTHORIZED: '当前环境未授权此脚本，请检查脚本审批及沙箱配置。',
};
export const message = (e: unknown) => {
  if (e instanceof ApiError) {
    if (e.code && Object.hasOwn(errors, e.code)) return errors[e.code];
    if ([403,404].includes(e.status)) return '当前内容已不可用或无权访问。';
    if (e.status === 409) return '名称冲突或版本已变化，请刷新后核对。';
    if (e.status === 413) return '文件或解析后的内容超出限制，请拆分后再导入。';
    if (e.status === 415) return '暂不支持此文件格式。';
    if (e.status === 422) return '内容无法处理，请检查文档是否包含可读取的文字，或核对脚本配置。';
    if (e.status === 400) return '请检查输入格式和长度。';
  }
  return serviceUnavailable;
};

// Keep text and script payloads out of query keys, logs and persisted mutation caches.
export function useRequest<T>() {
  const mounted = useRef(true);
  const inflight = useRef<AbortController | null>(null);
  const [pending, setPending] = useState(false);
  const [error, setError] = useState('');
  const [unknown, setUnknown] = useState(false);
  const [data, setData] = useState<T>();
  useEffect(() => {
    mounted.current = true;
    return () => { mounted.current = false; inflight.current?.abort(); };
  }, []);
  function reset() {
    if (!mounted.current || inflight.current || unknown) return;
    setData(undefined);
    setError('');
  }
  function upload(path: string, file: File, folder: string) {
    const headers: Record<string, string> = {
      'Content-Type': 'application/octet-stream',
      'X-Knowledge-Name': encodeURIComponent(file.name),
    };
    if (folder.trim()) headers['X-Knowledge-Folder'] = encodeURIComponent(folder.trim());
    return submit(path, file, 'POST', headers);
  }
  async function submit(path: string, payload: unknown, method: 'POST'|'DELETE'|'search' = 'POST',
    headers?: Record<string, string>) {
    if (!mounted.current || inflight.current || unknown) return;
    const controller = new AbortController();
    inflight.current = controller;
    setPending(true);
    setData(undefined);
    setError('');
    const key = method === 'search' ? '' : clientUuid();
    try {
      const result = await api<T>(path, {
        method: method === 'DELETE' ? method : 'POST',
        signal: controller.signal,
        ...(key && {headers: {...headers, 'Idempotency-Key': key}}),
        ...(payload !== undefined && {body: payload instanceof File ? payload : JSON.stringify(payload)}),
      });
      if (!controller.signal.aborted) {
        setData(result);
        return result;
      }
    } catch (cause) {
      if (controller.signal.aborted) return;
      if (cause instanceof ApiError && cause.code && Object.hasOwn(errors, cause.code)) setError(message(cause));
      else if (key && (!(cause instanceof ApiError) || cause.status >= 500 || cause.status === 408 ||
        /UNKNOWN|IN_PROGRESS/.test(cause.code ?? ''))) {
        setUnknown(true);
        setError('未确认操作结果，请先核对记录，避免重复提交。请求编号 ' + key);
      } else setError(message(cause));
    } finally {
      inflight.current = null;
      if (!controller.signal.aborted) setPending(false);
    }
  }
  return {data, error, pending, unknown, submit, upload, reset};
}
