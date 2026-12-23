import { api, ApiError } from '@/shared/api/client';
import { clientUuid } from '@/shared/lib/uuid';

export type Asset = {
  id: string; sessionId: string; versionId: string; revision: number; sha256: string;
  mime: string; size: number; name: string; status: 'ready'; createdAt: string;
  source?: string; width?: number; height?: number;
};
export type Mode = 'ocr' | 'vision' | 'both';
export type Part = {
  status: 'running' | 'succeeded' | 'cancelled' | 'failed' | 'unknown';
  text?: string; error?: string;
};
export type Analysis = {
  requestId: string; mode: Mode; createdAt: string; ocr?: Part; vision?: Part;
  prompt?: string; model?: string;
};
export type AnalysisOptions = { mode: Mode; deploymentId?: string; prompt?: string };

const base = '/asset-library';
export function assetPin({ id, sessionId, versionId, revision, sha256 }: Asset) {
  return { id, sessionId, versionId, revision, sha256 };
}
const relative = (asset: Asset, action: 'content' | 'analyses') =>
  base + '/' + encodeURIComponent(asset.id) + '/' + action + '?versionId=' + encodeURIComponent(asset.versionId);

export function contentUrl(asset: Asset, download = false) {
  return '/api' + relative(asset, 'content') + (download ? '&download=1' : '');
}

export function listAssets(cursor: string | null, signal: AbortSignal, pageSize: number) {
  const params = new URLSearchParams({ limit: String(pageSize) });
  if (cursor) params.set('cursor', cursor);
  return api<{ items: Asset[]; nextCursor: string | null }>(
    base + '?' + params, { signal });
}

export async function removeAsset(asset: Asset, signal: AbortSignal): Promise<void> {
  await api(base + '/delete', { method: 'POST', body: JSON.stringify(assetPin(asset)), signal });
}

const errors: Record<string, string> = {
  OCR_UNAVAILABLE: '服务器尚未配置本地文字识别。',
  OCR_FAILED: '本地识别失败，请检查图片和识别环境。',
  OCR_TIMEOUT: '文字识别超时，请使用较小的图片。',
  OCR_NO_TEXT: '未识别到文字。',
  OCR_BUSY: '文字识别服务繁忙。',
  OCR_OUTPUT_LIMIT: '识别出的文字过长，请分图处理。',
  MODEL_VISION_UNSUPPORTED: '模型不支持图片理解，请选择视觉模型。',
  VISION_EMPTY: '视觉模型未返回文字。',
  VISION_FAILED: '视觉模型调用失败，请核对模型配置。',
  MODEL_CHANGED: '模型配置发生变更，请刷新后重新选择。',
  VISION_OUTPUT_LIMIT: '模型输出超过上限。',
  ANALYSIS_UNKNOWN: '处理结果待核对，请勿重复提交。',
  ANALYSIS_BUSY: '识别队列已满。',
  ASSET_UNAVAILABLE: '附件已不可用，请刷新列表。',
};
function display(value: Analysis): Analysis {
  for (const part of [value.ocr, value.vision])
    if (part?.error) part.error = errors[part.error] ?? '识别未完成，请检查附件或服务配置。';
  return value;
}

export async function history(asset: Asset, signal: AbortSignal): Promise<Analysis[]> {
  return (await api<{ items: Analysis[] }>(relative(asset, 'analyses'), { signal })).items.map(display);
}
export async function lookup(asset: Asset, requestId: string, signal?: AbortSignal) {
  return display(await api<Analysis>(relative(asset, 'analyses') + '&requestId=' + encodeURIComponent(requestId), { signal }));
}
export async function cancelAnalysis(asset: Asset, requestId: string) {
  return display(await api<Analysis>(base + '/cancel', {
    method: 'POST', body: JSON.stringify({ pin: assetPin(asset), requestId }),
    signal: AbortSignal.timeout(10000),
  }));
}

function wait(signal: AbortSignal) {
  return new Promise<void>((resolve, reject) => {
    signal.throwIfAborted();
    const abort = () => { clearTimeout(timer); reject(signal.reason); };
    const timer = setTimeout(() => { signal.removeEventListener('abort', abort); resolve(); }, 900);
    signal.addEventListener('abort', abort, { once: true });
  });
}

/** One explicit submission. An uncertain response is looked up, never resubmitted. */
export async function analyze(asset: Asset, options: AnalysisOptions, signal: AbortSignal,
    onUpdate: (value: Analysis) => void): Promise<Analysis> {
  signal.throwIfAborted();
  const requestId = clientUuid();
  const body = { pin: assetPin(asset), requestId, mode: options.mode,
    ...(options.mode === 'ocr' ? {} : { deploymentId: options.deploymentId, prompt: options.prompt }) };
  let current: Analysis;
  try {
    try {
      // Allow the short admission request to resolve so cancellation cannot overtake it.
      current = display(await api<Analysis>(base + '/analyses', {
        method: 'POST', body: JSON.stringify(body), signal: AbortSignal.timeout(12000),
      }));
    } catch (error) {
      if (error instanceof ApiError && error.status < 500) throw error;
      signal.throwIfAborted();
      current = await lookup(asset, requestId, signal);
    }
    const deadline = Date.now() + 310000;
    while (true) {
      signal.throwIfAborted();
      onUpdate(current);
      if (![current.ocr, current.vision].some(part => part?.status === 'running')) return current;
      if (Date.now() > deadline) throw new Error('识别仍在处理中。');
      await wait(signal);
      current = await lookup(asset, requestId, signal);
    }
  } catch (error) {
    if (signal.aborted) return cancelAnalysis(asset, requestId);
    throw error;
  }
}
