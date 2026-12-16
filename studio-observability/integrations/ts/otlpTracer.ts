/**
 * Zero-dependency TypeScript/Node in-process structured span emitter for studio-observability.
 * Pushes strongly-typed GenAI spans directly to POST /v1/spans (no fragile log scraping).
 */
export interface DirectSpanPayload {
  trace_id: string;
  span_id: string;
  parent_span_id?: string | null;
  name: string;
  kind: 'agent' | 'llm' | 'tool' | 'handoff' | 'guardrail' | 'retriever' | 'embedding' | 'evaluation';
  service_name: string;
  provider?: string;
  model?: string;
  agent_id?: string;
  agent_name?: string;
  session_id?: string;
  run_id?: string;
  tool_name?: string;
  status?: 'ok' | 'error';
  status_message?: string;
  start_time_ms: number;
  end_time_ms: number;
  input_tokens?: number;
  output_tokens?: number;
  cache_read_tokens?: number;
  reasoning_tokens?: number;
  input?: unknown;
  output?: unknown;
  reasoning?: unknown;
  attributes?: Record<string, unknown>;
}

function randomHex(bytes: number): string {
  const arr = new Uint8Array(bytes);
  crypto.getRandomValues(arr);
  return Array.from(arr, (b) => b.toString(16).padStart(2, '0')).join('');
}

export function createTraceId(): string {
  return randomHex(16);
}

export function createSpanId(): string {
  return randomHex(8);
}

export function formatTraceparent(traceId: string, spanId: string): string {
  return `00-${traceId}-${spanId}-01`;
}

export class StudioSpanPusher {
  readonly #endpoint: string;
  #token?: string;
  #failedSpans = 0;
  private readonly queue: DirectSpanPayload[] = [];
  private readonly maxQueueSize: number;

  constructor(
    baseUrl = 'http://127.0.0.1:18116',
    maxQueueSize = 1024
  ) {
    this.#endpoint = `${baseUrl.replace(/\/$/, '')}/v1/spans`;
    this.maxQueueSize = maxQueueSize;
  }

  /** One Node service queue per workspace. Never bundle deployment secrets into a browser. */
  static fromEnv(): StudioSpanPusher {
    const runtime = globalThis as typeof globalThis & {
      process?: { release?: { name?: string }, env?: Record<string, string | undefined> }
    };
    if (typeof window !== 'undefined' || runtime.process?.release?.name !== 'node') {
      throw new Error('Observation credentials require a server runtime');
    }
    const env = runtime.process.env;
    const token = env?.STUDIO_OBS_INGEST_TOKEN;
    if (!token || !/^[a-zA-Z0-9._~+/-]+=*$/.test(token)) {
      throw new Error('Invalid observation ingest token');
    }
    const address = env?.STUDIO_OBS_URL?.replace(/\/$/, '') ?? '';
    let origin: URL;
    try {
      origin = new URL(address);
    } catch {
      throw new Error('Invalid observation origin');
    }
    if (origin.origin !== address || origin.port === '0' || !['http:', 'https:'].includes(origin.protocol)
        || (!['127.0.0.1', 'localhost'].includes(origin.hostname)
            && (origin.protocol !== 'https:' || env?.STUDIO_TRUSTED_OBS_ORIGIN !== address))) {
      throw new Error('Untrusted observation origin');
    }
    const pusher = new StudioSpanPusher(address);
    pusher.#token = token;
    return pusher;
  }

  enqueue(span: DirectSpanPayload): boolean {
    if (this.queue.length >= this.maxQueueSize) {
      return false; // Drop-safe backpressure
    }
    this.queue.push(span);
    return true;
  }

  get failedSpans(): number {
    return this.#failedSpans;
  }

  async flush(): Promise<void> {
    if (!this.queue.length) return;
    const batch = this.queue.splice(0, 64);
    try {
      const headers: Record<string, string> = { 'Content-Type': 'application/json' };
      if (this.#token) headers.Authorization = 'Bearer ' + this.#token;
      const response = await fetch(this.#endpoint, {
        method: 'POST',
        headers,
        redirect: 'error',
        credentials: 'omit',
        body: JSON.stringify({ spans: batch }),
        signal: AbortSignal.timeout(3000),
      });
      await response.body?.cancel();
      if (!response.ok) this.#failedSpans += batch.length;
    } catch {
      // Graceful degradation: never break business requests when collector is unavailable
      this.#failedSpans += batch.length;
    }
  }
}
