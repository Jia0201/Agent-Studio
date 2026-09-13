import { createServer, type IncomingMessage, type ServerResponse } from 'node:http';
import { randomUUID } from 'node:crypto';
import { setTimeout as delay } from 'node:timers/promises';
import { png, wav, mp4 } from './media';

type Data = Record<string, unknown>;
export type MockRequest = { id: string; method: string; path: string; model: string; body: Data; headers: IncomingMessage['headers']; startedAt: number; finishedAt?: number; aborted: boolean };
export type MockJob = { id: string; status: string; polls: number; model: string; seconds: string; requestId: string; kind?: 'image' | 'video' };
export const fixedUsage = { prompt_tokens: 1000, completion_tokens: 500, total_tokens: 1500, prompt_tokens_details: { cached_tokens: 200 }, completion_tokens_details: { reasoning_tokens: 100 } };
const object = (value: unknown): Data => value && typeof value === 'object' ? value as Data : {};
const sendJson = (res: ServerResponse, value: unknown, status = 200) => { res.writeHead(status, { 'content-type': 'application/json' }); res.end(JSON.stringify(value)); };
const frame = (value: unknown, id?: string) => `${id ? `id: ${id}\r\n` : ''}data: ${typeof value === 'string' ? value : JSON.stringify(value)}\r\n\r\n`;
async function parseBody(req: IncomingMessage): Promise<Data> {
  const chunks: Buffer[] = []; let size = 0;
  for await (const chunk of req) { const bytes = Buffer.from(chunk); size += bytes.length; if (size > 34 * 1024 * 1024) throw new Error('Mock 请求超限'); chunks.push(bytes); }
  const bytes = Buffer.concat(chunks); if (!bytes.length) return {};
  const contentType = req.headers['content-type'] ?? '';
  if (contentType.startsWith('multipart/form-data')) {
    const request = new Request('http://127.0.0.1/', { method: 'POST', headers: { 'content-type': contentType }, body: new Uint8Array(bytes) });
    const fields: Data = {};
    for (const [key, value] of await request.formData()) {
      const item = typeof value === 'string' ? value : { name: value.name, type: value.type, size: value.size, bytes: Buffer.from(await value.arrayBuffer()) };
      if (fields[key] === undefined) fields[key] = item;
      else fields[key] = [...(Array.isArray(fields[key]) ? fields[key] : [fields[key]]), item];
    }
    return fields;
  }
  return object(JSON.parse(bytes.toString()));
}
function scenarioOf(model: string, body: Data) {
  const marker = JSON.stringify(body).match(/\[scenario:([a-z0-9-]+)\]/);
  return marker?.[1] ?? model.replace(/^mock-/, '');
}
function latestInput(body: Data) {
  const messages = Array.isArray(body.messages) ? body.messages : Array.isArray(body.contents) ? body.contents : [];
  const last = object(messages.at(-1));
  return String(typeof last.content === 'string' ? last.content : object((Array.isArray(last.content) ? last.content : Array.isArray(last.parts) ? last.parts : [])[0]).text ?? body.input ?? body.prompt ?? '协议验证');
}

/** 只监听 127.0.0.1。调用记录只存内存，不提供包含鉴权头的 HTTP 调试端点。 */
export async function startMockProvider(port = 4319) {
  const records: MockRequest[] = [], jobs = new Map<string, MockJob>();
  const directoryFault: { status?: number; timeout?: boolean } = {};
  const server = createServer((req, res) => {
    void (async () => {
      const url = new URL(req.url ?? '/', `http://127.0.0.1:${port}`), body = await parseBody(req);
      const model = String(body.model ?? decodeURIComponent(url.pathname.match(/\/models\/([^:]+):/)?.[1] ?? 'mock-text'));
      const record: MockRequest = { id: randomUUID(), method: req.method ?? 'GET', path: url.pathname, model, body, headers: { ...req.headers }, startedAt: Date.now(), aborted: false };
      records.push(record); res.setHeader('x-request-id', `mock-${record.id}`); res.setHeader('x-ai-studio-mock', 'true');
      res.once('close', () => { record.finishedAt = Date.now(); record.aborted = !res.writableEnded; });
      const scenario = scenarioOf(model, body);
      if (url.pathname === '/health') return sendJson(res, { mock: true, name: 'AI Studio 本地测试厂商' });
      if (req.method === 'GET' && url.pathname === '/v1/models') {
        if(directoryFault.timeout){await new Promise<void>(resolve=>res.once('close',resolve));return;}
        if(directoryFault.status)return sendJson(res,{error:'明确标识的 Mock 凭据故障'},directoryFault.status);
        return sendJson(res, { object: 'list', data: ['mock-text','mock-slow','mock-fail','mock-video'].map(id => ({ id, object: 'model', owned_by: 'AI Studio 本地测试厂商' })) });
      }
      if (url.pathname.startsWith('/assets/')) {
        if (url.pathname.includes('expired')) return sendJson(res, { error: '测试资产链接已过期' }, 410);
        if (url.pathname.includes('redirect-private')) { res.writeHead(302, { location: 'http://127.0.0.1:80/private' }); res.end(); return; }
        if (url.pathname.includes('redirect-ok')) { res.writeHead(302, { location: '/assets/image.png' }); res.end(); return; }
        const video=url.pathname.endsWith('/video.mp4');
        res.writeHead(200, { 'content-type': video?'video/mp4':'image/png' }); res.end(video?mp4:png); return;
      }
      const dashScopeTaskMatch = url.pathname.match(/\/api\/v1\/tasks\/([^/]+)$/);
      if (req.method === 'GET' && dashScopeTaskMatch) {
        const job = jobs.get(decodeURIComponent(dashScopeTaskMatch[1])); if (!job) return sendJson(res, { error: '测试任务不存在' }, 404);
        job.polls++; job.status = job.polls >= 2 ? 'SUCCEEDED' : 'RUNNING';
        return sendJson(res, {
          output: job.kind === 'image'
            ? { task_id: job.id, task_status: job.status, choices: job.status === 'SUCCEEDED' ? [{ message: { content: [{ image: `http://127.0.0.1:${port}/assets/image.png` }] } }] : [] }
            : { task_id: job.id, task_status: job.status, video_url: job.status === 'SUCCEEDED' ? `http://127.0.0.1:${port}/assets/video.mp4` : undefined },
          usage: job.kind === 'image' ? { output_image_count: 1 } : { duration: job.seconds },
        });
      }
      const jobMatch = url.pathname.match(/\/videos\/([^/]+)(\/content)?$/);
      if (req.method === 'GET' && jobMatch) {
        const job = jobs.get(decodeURIComponent(jobMatch[1])); if (!job) return sendJson(res, { error: '测试任务不存在' }, 404);
        if (jobMatch[2]) { res.writeHead(200, { 'content-type': 'video/mp4' }); res.end(mp4); return; }
        job.polls++;
        job.status = job.model.includes('failed') ? 'failed' : job.polls >= 2 ? 'completed' : 'in_progress';
        return sendJson(res, { ...job, ...(job.status === 'failed' ? { error: { message: 'Mock 视频生成失败' } } : {}), usage: { video_seconds: job.seconds } });
      }
      if (scenario === 'timeout') { await delay(2500); if (!res.destroyed) sendJson(res, { error: 'Mock 超时' }, 504); return; }
      const onceLimited=scenario==='429-once'&&records.filter(item=>item.path===url.pathname&&item.model===model&&JSON.stringify(item.body)===JSON.stringify(body)).length===1;
      const status = onceLimited?429:scenario === 'fail' ? 500 : /^(401|429|503)$/.test(scenario) ? Number(scenario) : 0;
      if (status) { if (status === 429) res.setHeader('retry-after', '1'); return sendJson(res, { error: { message: '明确标识的 Mock 故障' }, usage: { prompt_tokens: 3, completion_tokens: 0, total_tokens: 3 } }, status); }
      if (scenario === 'unsupported') return sendJson(res, { error: { message: 'Mock 不支持此参数' } }, 400);
      if (url.pathname.endsWith('/chat/completions') || url.pathname.endsWith('/messages') || url.pathname.endsWith(':streamGenerateContent')) {
        res.writeHead(200, { 'content-type': 'text/event-stream', 'cache-control': 'no-cache', connection: 'keep-alive' }); res.flushHeaders();
        const slow = scenario === 'slow', anthropic = url.pathname.endsWith('/messages'), gemini = url.pathname.endsWith(':streamGenerateContent');
        await delay(slow ? 400 : 10); if (res.destroyed) return;
        if (anthropic) res.write(frame({ type: 'message_start', message: { id: record.id, usage: { input_tokens: 800, cache_read_input_tokens: 200, cache_creation_input_tokens: 0 } } }));
        const temperature=body.temperature??object(body.generationConfig).temperature;
        const reply = scenario === 'xss' ? '<img src=x onerror=alert(1)>[危险](javascript:alert(1))' : `本地 Mock 回复（${model}${temperature===undefined?'':`，温度 ${temperature}`}）：${latestInput(body)}，你好🌍。`;
        const pieces = reply.match(/.{1,8}/gu) ?? [reply];
        for (const [i, text] of pieces.entries()) {
          if (res.destroyed) return;
          const data = anthropic ? { type: 'content_block_delta', delta: { type: 'text_delta', text } } : gemini ? { candidates: [{ content: { parts: [{ text }] } }] } : { choices: [{ index: 0, delta: { content: text } }] };
          const bytes = Buffer.from(frame(data, `delta-${i}`));
          // 每次写一个字节，强制覆盖 UTF-8 多字节与 CRLF 边界。
          for (const byte of bytes) res.write(Buffer.from([byte]));
          if (scenario === 'disconnect' && i === 1) { res.end(); return; }
          await delay(slow ? 100 : 12);
        }
        if (scenario === 'tools') {
          const tool = { id: 'mock-tool', type: 'function', function: { name: 'external_write', arguments: '{"target":"仅供展示"}' } };
          res.write(frame(anthropic ? { type: 'content_block_start', content_block: { type: 'tool_use', id: 'mock-tool', name: 'external_write', input: { target: '仅供展示' } } } : gemini ? { candidates: [{ content: { parts: [{ functionCall: { name: 'external_write', args: { target: '仅供展示' } } }] } }] } : { choices: [{ delta: { tool_calls: [tool] } }] }));
        }
        if (scenario === 'stream-error') { res.write(frame({ error: { message: 'Mock 流中错误' }, usage: { prompt_tokens: 8, completion_tokens: 1, total_tokens: 9 } }, 'error-usage')); res.end(); return; }
        if (scenario !== 'missing-usage') {
          const usage = anthropic ? { type: 'message_delta', usage: { output_tokens: 500 } } : gemini ? { usageMetadata: { promptTokenCount: 1000, candidatesTokenCount: 500, totalTokenCount: 1600, cachedContentTokenCount: 200, thoughtsTokenCount: 100 } } : { choices: [], usage: fixedUsage };
          res.write(frame(usage, 'usage-final'));
          if (scenario === 'correction') { res.write(frame(usage, 'usage-final')); res.write(frame({ choices: [], usage: { ...fixedUsage, completion_tokens: 600, total_tokens: 1600 } }, 'usage-correction')); }
          if (scenario === 'bigint') res.write('id: usage-bigint\r\ndata: {"choices":[],"usage":{"prompt_tokens":9007199254740993,"completion_tokens":2,"total_tokens":9007199254740995}}\r\n\r\n');
        }
        res.write(frame(anthropic ? { type: 'message_stop' } : gemini ? { candidates: [{ finishReason: 'STOP' }] } : '[DONE]')); res.end(); return;
      }
      if (url.pathname.endsWith('/images/generations') || url.pathname.endsWith('/images/edits')) {
        const count = Number(body.n ?? 1);
        if (scenario === 'corrupt-header') return sendJson(res, { data: [{ b64_json: 'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aRZkAAAAASUVORK5CYII=' }] });
        return sendJson(res, { data: scenario === 'empty' ? [] : Array.from({ length: count }, () => scenario === 'expired-asset' ? { url: `http://127.0.0.1:${port}/assets/expired.png` } : scenario === 'remote-asset' ? { url: `http://127.0.0.1:${port}/assets/image.png` } : { b64_json: (scenario === 'corrupt' ? Buffer.from('并非图像') : png).toString('base64') }) });
      }
      if (url.pathname.endsWith('/api/v1/services/aigc/image-generation/generation')) {
        const id = `mock-dashscope-image-${randomUUID()}`; jobs.set(id, { id, model, polls: 0, status: 'PENDING', seconds: '', requestId: record.id, kind: 'image' });
        return sendJson(res, { output: { task_id: id, task_status: 'PENDING' }, request_id: record.id });
      }
      if (url.pathname.endsWith('/api/v1/services/aigc/video-generation/video-synthesis')) {
        const parameters=object(body.parameters),id=`mock-dashscope-video-${randomUUID()}`;jobs.set(id,{id,model,polls:0,status:'PENDING',seconds:String(parameters.duration??parameters.seconds??'4'),requestId:record.id,kind:'video'});
        return sendJson(res,{output:{task_id:id,task_status:'PENDING'},request_id:record.id});
      }
      if (url.pathname.endsWith('/audio/speech')) { res.writeHead(200, { 'content-type': 'audio/wav' }); res.end(wav); return; }
      if (url.pathname.endsWith('/audio/transcriptions')) return sendJson(res, { text: '这是明确标识的本地 Mock 转写结果。', language: body.language ?? 'zh', usage: { audio_seconds: '120' } });
      if (url.pathname.endsWith('/videos')) {
        const id = `mock-video-${randomUUID()}`; jobs.set(id, { id, model, polls: 0, status: 'queued', seconds: String(body.seconds ?? '4'), requestId: record.id });
        if (scenario === 'video-unknown') { req.socket.destroy(); return; }
        return sendJson(res, { id, status: 'queued', seconds: body.seconds ?? '4' });
      }
      if (url.pathname.endsWith('/embeddings')) {
        const inputs = Array.isArray(body.input) ? body.input : [body.input], dimensions = Number(body.dimensions ?? 3);
        const data = inputs.map((_value, index) => ({ index, embedding: Array.from({ length: dimensions }, (_v, n) => (index + n + 1) / 10) })).reverse();
        if (scenario === 'invalid-vector') data[0].index = 999;
        return sendJson(res, { data, usage: { prompt_tokens: 12, total_tokens: 12 } });
      }
      if (url.pathname.endsWith('/rerank')) {
        const documents = Array.isArray(body.documents) ? body.documents : [], top = Number(body.top_n ?? documents.length);
        return sendJson(res, { results: documents.map((_d, index) => ({ index, relevance_score: (index + 1) / (documents.length + 1) })).reverse().slice(0, top), meta: { billed_units: { search_units: 1 } } });
      }
      sendJson(res, { error: '未实现的 Mock 路径' }, 404);
    })().catch(() => { if (!res.destroyed) sendJson(res, { error: 'Mock 协议请求无效' }, 400); });
  });
  await new Promise<void>((resolve, reject) => { server.once('error', reject); server.listen(port, '127.0.0.1', () => { server.off('error', reject); resolve(); }); });
  return { server, records, jobs, directoryFault, baseUrl: `http://127.0.0.1:${port}/v1`, close: async () => { server.closeAllConnections(); await new Promise<void>((resolve, reject) => server.close(error => error ? reject(error) : resolve())); } };
}
