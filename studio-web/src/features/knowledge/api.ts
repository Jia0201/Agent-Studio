import { serviceUnavailable } from '@/shared/api/errorMessage';
import { useEffect, useRef, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { api, ApiError, type Actor } from '@/shared/api/client';
import { clientUuid } from '@/shared/lib/uuid';

export type Pin = { id: string; revision: string };
export type Base = Pin & {
  name: string; knowledgeId?: string; description: string; documentCount: number;
  updatedAt: number; canManage: boolean; visibility: 'tenant'|'workspace'; editRevision?: string;
};
export const scopeLabel = (base:Pick<Base,'visibility'>) => base.visibility === 'workspace' ? '仅当前空间' : '本租户全部空间';
export type ModelRef = {id:string; version:number};
export type RecallMode = 'hybrid'|'text'|'vector';
export type Fusion = 'rrf'|'weighted';
export const defaultRetrieval = {
  faqMin:0, entityMin:0, fusionMin:0, recallDepth:20, semanticWeight:0.75, bm25Min:0, vectorMin:-1,
  rrfK:60, rerankDepth:24, rerankMin:0, topK:5,
};
export type Retrieval = typeof defaultRetrieval & {mode?:RecallMode; fusion?:Fusion};
export type ChunkMode = 'auto'|'fixed'|'paragraph'|'semantic'|'qa';
export type Chunking = {mode:ChunkMode; size:number; overlap:number; parentSize:number; semanticThreshold:number; separator?:string; parentSeparator?:string; minSize?:number; cleanWhitespace?:boolean;
  headingLevel?:number; tableMode?:'whole'|'rows'; rowsPerChunk?:number};
export const defaultChunking:Chunking = {mode:'paragraph', size:800, overlap:0, parentSize:2400, semanticThreshold:0.55};
export const chunkModes = {
  fixed:'定长切片', paragraph:'按段落切片', semantic:'语义切片',
};
export const defaultVector = {
  strategy:'combined' as 'combined'|'multi', batchSize:10, includeTitle:true, includeSummary:true, includeFaq:true, includeEntities:true,
};
export type Vector = typeof defaultVector;
export const defaultEnrichment = {
  chunkSummary:false, entities:false, keywords:false, times:false, faq:false, queryRewrite:false, queryExpand:false, queryDecompose:false, semanticConfirm:false,
};
export type Enrichment = typeof defaultEnrichment;
export type QueryPolicy = {
  rewrite:'auto'|'normalize'|'keywords'|'context'; expand:'auto'|'synonyms'|'aliases'|'domain'; limit:number; vocabulary:string;
};
export const autoQueryPolicy:QueryPolicy = {rewrite:'auto',expand:'auto',limit:2,vocabulary:''};
export type FileProcessing = {
  chunking:Chunking; vector:Vector; parentChild:boolean; multimodal:boolean;
  enrichment:Pick<Enrichment,'chunkSummary'|'entities'|'keywords'|'faq'> & {times?:boolean};
  segmentation?:ModelRef; generation?:ModelRef; vision?:ModelRef;
};
export type Processing = {
  modelRerank?:boolean; nativeImage?:boolean; autoQuerySupported?:boolean; librarySummary?:string;
  queryTrialSupported?:boolean; queryConfigured?:boolean;
  revision:string; enabled?:boolean; embedding?:ModelRef; rerank?:ModelRef; vision?:ModelRef;
  generation?:ModelRef; enrichment?:Partial<Enrichment> & {queryPolicy?:Partial<QueryPolicy>}; retrieval?:Partial<Retrieval>;
  chunking?:Partial<Chunking>; vector?:Partial<Vector>;
  multimodal:boolean; parentChild:boolean; elastic:boolean; elasticConfigured:boolean;
  canConfigure:boolean;
  models:(ModelRef & {name:string; embedding:boolean; rerank:boolean; multimodal:boolean; vision:boolean; chat?:boolean})[];
};
export const enhanced = (settings?:Processing) => settings?.enabled ?? !!settings?.embedding;
export type Usage = {calls:number; tokens:number; reported:number; elapsedMs:number};
export type Doc = Pin & {
  name: string; folder: string; chunkCount: number; size: number; updatedAt: number;
  processing?:FileProcessing; chunkRevision?:string; enrichmentFailures?:number; manual?:boolean; chunkMode?:string; indexStage?:string; indexProgress?:number; dimensions?:number; processingMs?:number; usage?:Usage;
  mimeType?:string; indexError?:string;
  indexStatus?:'paused'|'pending'|'processing'|'ready'|'failed'|'outdated'|'unconfigured';
};
export type Catalog = {
  items: Base[]; scripts: (Pin & {name: string})[]; sandboxEnabled: boolean; recallPagination?:boolean;
};
export type Detail = {base: Base; documents: Doc[]; processing?:Processing};
export type Locator = {index: number; page: number; startLine: number; endLine: number; heading: string};
export type Chunk = Locator & {
  table?:boolean; matchStart?:number; matchLength?:number; chunkId?:string; times?:string[]; text: string; parentIndex?:number; parentText?:string; kind?:'image'|'text'; caption?:string; imageUrl?:string;
  enrichmentError?:string; summary?:string; entities?:string[]; keywords?:string[]; faq?:{question:string;answer:string;evidence?:string}[]; imageUrls?:string[]; imageCaptions?:string[];
};
// Pre-ID responses use the original document namespace. Explicit resplits issue a new one.
export const chunkIdentifier = (documentId:string, chunk:Chunk) =>
  chunk.chunkId || documentId + ':' + (chunk.index + 1);
export type Original = {document: Doc; chunks: Chunk[]};
export type Preview = {chunks:Chunk[]; chunkCount:number; chunkMode:string};
export type Source = {baseId: string; documentId: string; revision: string; name: string; chunk: Locator};
export type Citation = Source & {number: number};
export type Result = {
  thresholds?:Partial<Pick<Retrieval,'bm25Min'|'vectorMin'|'faqMin'|'entityMin'|'fusionMin'|'rerankMin'>>;
  mode: 'text' | 'hybrid' | 'vector'; tookMs: number; stages?:string[]; warnings?:string[]; queryVariants?:string[]; queryOrigins?:string[];
  counts?:Record<'bm25'|'character'|'vector'|'faq'|'entity'|'unique'|'fused'|'ranked'|'confirmed'|'returned',number>;
  timings?:Record<string,number>; usage?:Usage;
  hits: (Omit<Source,'baseId'> & {
    chunkRevision?:string; chunk: Chunk; score: number; bm25: number; bm25Relative?:number; elasticRelative?:number; similarity: number;
    lexicalRank: number; characterRank: number; exact: boolean;
    faqRank?:number; faqScore?:number; entityRank?:number; entityScore?:number;
    fusionRank?:number; fusionScore?:number; vectorScore?:number; vectorRank?:number; rerankScore?:number; rrfScore?:number;
    elasticRank?:number; elasticScore?:number; mimeType?:string;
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
export function locationLabel(chunk: Locator & {kind?:string}, filename = '') {
  if (chunk.kind === 'image') return '图片';
  const line = chunk.startLine === chunk.endLine ? chunk.startLine : chunk.startLine + '–' + chunk.endLine;
  if (/\.xlsx?$/i.test(filename)) return '工作表 ' + chunk.page + ' · 第 ' + line + ' 行';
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
export function useDetail(id:string, enabled = true) {
  return useQuery({
    queryKey:[...useScopeKey(), 'base', id], queryFn:({signal}) => api<Detail>(basePath(id), {signal}),
    enabled, refetchInterval:5000, retry:false, gcTime:0,
  });
}
export const maintenance = '请由创建者或管理员在知识库所属的工作空间维护。';
const errors: Record<string,string> = {
  KNOWLEDGE_RECORD_NOT_FOUND: '未找到该召回记录，请刷新列表。',
  KNOWLEDGE_ES_NOT_CONFIGURED: '尚未配置召回记录存储。',
  KNOWLEDGE_UNAVAILABLE: '知识服务暂不可用，请检查服务连接后重试。',
  KNOWLEDGE_PLATFORM_UNAVAILABLE: '知识服务暂时无法访问平台，请稍后重试。',
  KNOWLEDGE_BUSY: '知识服务正在处理其他请求，请稍后重试。',
  KNOWLEDGE_INVALID_RESPONSE: '知识服务返回的数据不完整，请重试。',
  KNOWLEDGE_ID_CONFLICT: '该知识库 ID 已被使用，请更换或留空自动生成。',
  KNOWLEDGE_ID_INVALID: '请使用不超过 80 个字符的知识库 ID，不含控制字符。',
  KNOWLEDGE_NAME_CONFLICT: '知识库名称已存在，请换个名称。',
  KNOWLEDGE_FILE_CONFLICT: '此目录已有同名文档，请修改文件名或换个目录。',
  KNOWLEDGE_DUPLICATE_CONTENT: '同一目录已存在内容相同的文档。',
  KNOWLEDGE_INVALID_PATH: '请用 / 分隔目录，不要以点、空格或斜杠开头或结尾。',
  KNOWLEDGE_FILE_EMPTY: '没有可提取的文字，请检查文件是否为空或为扫描件。',
  KNOWLEDGE_FILE_INVALID: '无法读取此文档，请核对文件格式与内容。',
  KNOWLEDGE_FILE_ENCRYPTED: '暂不支持加密文件。',
  KNOWLEDGE_FILE_UNSUPPORTED: '暂不支持此文件格式。',
  KNOWLEDGE_FILE_TOO_LARGE: '单份文档不能超过 50 MiB。',
  KNOWLEDGE_INDEX_LIMIT: '解析内容或知识库索引超出容量限制，请拆分文档或精简资料后再导入。',
  KNOWLEDGE_IMPORT_BUSY: '其他文档正在导入，请稍后再试。',
  KNOWLEDGE_QUERY_INVALID: '没有可检索的内容，请输入关键词或问题。',
  KNOWLEDGE_CONFIRM_FAILED: '语义确认未完成，本次未返回未经确认的片段。',
  KNOWLEDGE_QUERY_EXPANSION_FAILED: '查询改写或扩展失败，已保留原始查询。',
  KNOWLEDGE_STORAGE_UNAVAILABLE: '文档存储暂不可用，请稍后重试。',
  KNOWLEDGE_OWNER_REQUIRED: maintenance,
  KNOWLEDGE_MODEL_UNAVAILABLE: '所选模型不可用，请检查模型版本、发布状态和权限。',
  KNOWLEDGE_MODEL_CALL_FAILED: '模型调用失败，请核对模型网关和所选模型的可用性，或切换模型后重建。',
  KNOWLEDGE_MODEL_INPUT: '模型不接受本次输入，请检查图片格式、文本长度和所选模型。',
  KNOWLEDGE_INDEX_FAILED: '索引加工未完成，请查看失败阶段并重建索引。',
  KNOWLEDGE_MODEL_CHANGED: '模型版本已变化，请重新选择模型并重建索引。',
  KNOWLEDGE_MODEL_RESPONSE: '模型返回的结果不可用，请检查模型配置。',
  KNOWLEDGE_INDEX_BUSY: '该文档正在加工中，请稍后查看索引状态。',
  KNOWLEDGE_INDEX_TIMEOUT: '文档加工超时，请重建索引。',
  KNOWLEDGE_IMAGE_INVALID: '无法处理图片，请使用有效的 PNG 或 JPEG 图片。',
  KNOWLEDGE_IMAGE_LIMIT: '图片分辨率过高，请缩小至 4000 万像素以内，单边不超过 32768 像素。',
  KNOWLEDGE_MULTIMODAL_REQUIRED: '图片仅按文件名查找。选择图像描述模型或支持图片的向量模型后可重建。',
  KNOWLEDGE_ES_UNAVAILABLE: 'Elasticsearch 暂不可用，请检查服务配置。',
  KNOWLEDGE_RERANK_UNAVAILABLE: '重排模型暂不可用。',
  KNOWLEDGE_REINDEX_REQUIRED: '部分文档缺少当前配置的索引，请在文档页重建。',
  KNOWLEDGE_RECALL_FAILED_DOCUMENT: '部分文档加工失败，未参与向量召回。',
  KNOWLEDGE_RECALL_PROCESSING_DOCUMENT: '部分文档尚未加工完成，未参与向量召回。',
  KNOWLEDGE_RECALL_PAUSED_DOCUMENT: '部分文档加工中断，未参与向量召回。',
  KNOWLEDGE_RECALL_UNCONFIGURED_DOCUMENT: '部分文档尚未配置索引，未参与向量召回。',
  KNOWLEDGE_VERSION_CONFLICT: '配置已变更，请关闭后重新打开并核对。',
  SKILL_VERSION_FORBIDDEN: '脚本版本已失效，请重新选择已获批脚本。',
  SKILL_EXECUTION_BUSY: '沙箱正在处理其他任务，请稍后再试。',
  SKILL_EXECUTION_MODE_NOT_AUTHORIZED: '当前环境未授权此脚本，请检查脚本审批及沙箱配置。',
};
export const processingIssue = (code?:string) =>
  code === 'KNOWLEDGE_VERSION_CONFLICT' ? '加工任务版本冲突，请重新加工。' :
  code && Object.hasOwn(errors, code) ? errors[code] : '加工或检索未完整执行，请核对设置后重试。';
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
  function documentRequest(path: string, file: File, folder: string, chunkMode?:ChunkMode|FileProcessing, method:'POST'|'preview' = 'POST', revision?:string) {
    const headers: Record<string, string> = {
      'Content-Type': 'application/octet-stream',
      'X-Knowledge-Name': encodeURIComponent(file.name),
    };
    if (folder.trim()) headers['X-Knowledge-Folder'] = encodeURIComponent(folder.trim());
    if (typeof chunkMode === 'string') headers['X-Knowledge-Chunk-Mode'] = chunkMode;
    else if (chunkMode) headers['X-Knowledge-Processing'] = encodeURIComponent(JSON.stringify(chunkMode));
    if (revision) headers['X-Knowledge-Profile-Revision'] = revision;
    return submit(path, file, method, headers);
  }
  async function submit(path: string, payload: unknown, method: 'POST'|'DELETE'|'search'|'preview' = 'POST',
    headers?: Record<string, string>) {
    if (!mounted.current || inflight.current || unknown) return;
    const controller = new AbortController();
    inflight.current = controller;
    setPending(true);
    setData(undefined);
    setError('');
    const key = method === 'search' || method === 'preview' ? '' : clientUuid();
    try {
      const result = await api<T>(path, {
        method: method === 'DELETE' ? method : 'POST',
        signal: controller.signal,
        headers:key ? {...headers, 'Idempotency-Key': key} : headers,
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
      if (inflight.current === controller) inflight.current = null;
      if (!controller.signal.aborted) setPending(false);
    }
  }
  function cancelRead() {
    inflight.current?.abort();
    inflight.current = null;
    setPending(false);
    reset();
  }
  return {data, error, pending, unknown, submit, upload:documentRequest, reset, cancelRead};
}
