import { useState } from 'react';
import { Check, Copy, ExternalLink } from 'lucide-react';
import { Button } from '@/shared/ui';
import { commitStudioLocation } from '@/router';
import '../styles/published-api-guide.css';

const csv = { name: 'orders.csv', contentBase64: 'b3JkZXJJZCxhbW91bnQKQTAwMSwwCg==' };

export function chatExample(url: string, stream: boolean, withFile: boolean) {
  const body = withFile
    ? { input: '请读取附件并汇总订单金额。', stream, fileAccess: true, attachments: [csv] }
    : { input: '你好', stream };
  return [
    `curl${stream ? ' -N' : ''} -X POST '${url.replaceAll("'", '%27')}'`,
    '  -H "Authorization: Bearer ${AGENT_API_KEY:?}"',
    '  -H "Idempotency-Key: ${REQUEST_ID:?}"',
    "  -H 'Content-Type: application/json'",
    `  -H 'Accept: ${stream ? 'text/event-stream' : 'application/json'}'`,
    `  --data-binary '${JSON.stringify(body, null, 2)}'`,
  ].join(' \\\n');
}

function CopyButton({ label, value }: { label: string; value: string }) {
  const [copied, setCopied] = useState('');
  const [error, setError] = useState(false);
  async function copy() {
    try {
      await navigator.clipboard.writeText(value);
      setCopied(value);
      setError(false);
    } catch {
      setError(true);
    }
  }
  return (
    <Button variant="outline" onClick={() => void copy()} aria-label={label}>
      {copied === value && !error ? <><Check/>已复制</> : <><Copy/>{error ? '请手动复制' : label}</>}
    </Button>
  );
}

export function PublishedApiGuide({ streamUrl, published }: {streamUrl:string; published:boolean}) {
  const [stream, setStream] = useState(true);
  const [withFile, setWithFile] = useState(true);
  const example = chatExample(streamUrl, stream, withFile);
  const local = ['127.0.0.1','localhost','[::1]'].includes(new URL(streamUrl).hostname);
  return (
    <section className="as-api-guide" aria-label="对外调用说明">
      <div className="as-api-endpoint">
        {!published && <span className="as-release-pill as-release-pill--warn" role="status">未发布 · 发布后可调用</span>}
        <strong>POST</strong>
        <input readOnly value={streamUrl} aria-label="开放接口地址" onFocus={e=>e.currentTarget.select()}/>
        <CopyButton label="复制地址" value={streamUrl}/>
        <a href="/settings?tab=api-keys" onClick={event=>{
          if (event.button || event.metaKey || event.ctrlKey || event.shiftKey || event.altKey) return;
          event.preventDefault();
          commitStudioLocation('/settings?tab=api-keys');
        }}>管理 API Key <ExternalLink/></a>
      </div>
      {local && <p className="as-api-local">当前地址仅本机可用。外部调用请将域名和端口替换为已部署的 HTTPS 网关地址，保留路径。</p>}
      <div className="as-api-columns">
        <section>
          <header>
            <h3>请求示例</h3>
            <label><input type="checkbox" checked={withFile} onChange={e=>setWithFile(e.target.checked)}/>携带附件</label>
            <label><input role="switch" type="checkbox" checked={stream} onChange={e=>setStream(e.target.checked)}/>流式输出</label>
          </header>
          <p>在服务端设置 <code>AGENT_API_KEY</code>。每条新消息先执行 <code>export REQUEST_ID=$(uuidgen)</code>，重连时保留原值。</p>
          <div className="as-api-code">
            <header><span>cURL · {stream?'SSE 事件流':'JSON 响应'}</span><CopyButton label="复制示例" value={example}/></header>
            <pre>{example}</pre>
          </div>
          {withFile && <p>示例内嵌一行订单数据。替换文件时同步修改名称和内容，可用 <code>openssl base64 -A -in orders.csv</code> 生成编码。</p>}
        </section>
        <section>
          <h3>调用说明</h3>
          <dl>
            <dt>鉴权与幂等</dt>
            <dd>使用此空间和应用授权的 Bearer API Key，仅保存在服务端。必填的 Idempotency-Key 为 1–120 位字母、数字或 <code>._:-</code>，不同消息不能共用。</dd>
            <dt>input · 必填</dt>
            <dd>非空文本，最多 32,768 个字符。首次调用省略 <code>sessionId</code>，后续对话使用同一密钥和返回的会话 ID。</dd>
            <dt>attachments · 可选</dt>
            <dd>每项只含文件名 <code>name</code> 和标准 Base64 字符串 <code>contentBase64</code>，不加 data URL 前缀。最多 8 个文件，单个 1 MiB，解码后合计 2 MiB，请求体最多 4 MiB。</dd>
            <dt>stream · {stream?'true（默认）':'false'}</dt>
            <dd aria-live="polite">{stream
              ? <>按 SSE 读取 <code>run.accepted</code>、进度和消息。以 <code>run.completed</code> 或 <code>run.failed</code> 为准。按完整消息推送，不逐字返回。若断线或等待结束仍未收到终态，保留原请求和幂等键，用 <code>Last-Event-ID</code> 或 <code>after</code> 续读。</>
              : <>等待本次运行的 JSON 结果。HTTP 200 时检查 <code>status</code>，成功读取 <code>text</code>，失败查看 <code>code</code> 和 <code>message</code>。HTTP 202 表示仍在处理，请使用原请求和原幂等键查询。</>}</dd>
          </dl>
          <details>
            <summary>返回示例与运行状态</summary>
            <p>等待窗口最长 5 分钟。<code>run.pending</code> 表示等待中，<code>run.progress</code> 表示运行进展，<code>message.completed</code> 表示一条完整消息。仅 <code>succeeded</code> 表示运行成功。</p>
            <pre className="as-api-response">{stream
              ? 'id: 8\nevent: run.completed\ndata: {"sessionId":"…","runId":"…","status":"succeeded","text":"已完成"}'
              : JSON.stringify({ sessionId:'…', runId:'…', status:'succeeded', text:'已完成', nextCursor:'8' },null,2)}</pre>
            <p>其他终态包括 <code>failed</code>、<code>timed_out</code>、<code>cancelled</code> 和 <code>unknown</code>，请按 <code>code</code> 和 <code>message</code> 处理。</p>
          </details>
          <details>
            <summary>文件能力、格式与下载</summary>
            <p>在接口地址末尾追加 <code>/agent-session-files</code>，使用同一密钥发送 GET 请求，确认 <code>enabled</code>。有附件时自动开启本轮文件能力，只需生成文件时传 <code>fileAccess: true</code>，纯文本可省略。</p>
            <p>文件名不可包含目录或重名。UTF-8 文本支持 txt、md、csv、tsv、json、jsonl、xml、yaml、yml、log。二进制支持 pdf、png、jpg、jpeg、gif、webp、docx、xlsx、pptx、zip、bin，具体解析取决于已授权的工具和模型。</p>
            <p>从结果的 <code>generatedFiles</code> 或 <code>attachments</code> 取文件 id，使用原密钥 GET 同一接口下的 <code>{'/agent-session-files/{sessionId}/{runId}/{fileId}'}</code>。</p>
          </details>
          <details>
            <summary>错误处理与重连</summary>
            <p>400 检查参数，401/403 核对密钥和应用权限。挂载需要验证成员身份的知识库时，API Key 无法代替成员登录。409 请先确认已有正式版本，再检查幂等冲突或文件能力。413 缩小文件，429 降低并发。</p>
            <p>收到 <code>stream.error</code>、<code>DELIVERY_RESULT_UNKNOWN</code> 或 <code>status: unknown</code> 时先核对运行状态，不要自动更换幂等键重发。断开连接不会取消执行。</p>
          </details>
        </section>
      </div>
    </section>
  );
}
