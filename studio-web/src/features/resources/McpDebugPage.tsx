import { useEffect, useRef, useState } from 'react';
import { AlertCircle, Check, Copy, Play, RotateCcw, Sparkles, Terminal } from 'lucide-react';
import type {
  McpHttpToolDraft, McpJson, McpSchema, McpToolCatalog, McpWorkspaceDetail, McpWorkspaceTestReceipt,
} from '@agent-studio/contracts/mcp/workspace';
import { Button, ErrorMessage, Select } from '@/shared/ui';
import { pretty } from '@/shared/api/client';
import { serviceUnavailable } from '@/shared/api/errorMessage';
import { SchemaForm } from './SchemaForm';
import { validateArguments } from './lib/schemaValues';

export type McpDebugActions = {
  unknownTest: boolean;
  onTest: (args: Record<string, McpJson>) => void;
  onResetUnknownTest?: () => void;
  onReconcileUnconfirmed?: () => void;
  hasUnconfirmedKey?: boolean;
  onExample: () => void;
  onGenerate: () => void;
  receipt: McpWorkspaceTestReceipt | null;
  history: McpWorkspaceTestReceipt[];
  onReadOperation: (id: string) => void;
  historyError?: string;
};

type Props = McpDebugActions & {
  active: boolean;
  detail?: McpWorkspaceDetail;
  tools: McpToolCatalog['tools'] | McpHttpToolDraft[];
  selected: string;
  onSelect: (name: string) => void;
  inputSchema: McpSchema;
  enabled: boolean;
  busy: boolean;
  busyLabel: string;
  dirty: boolean;
  locked: boolean;
  error?: string;
};

function parseFieldErrors(messages: string[], inlineInvalid: Record<string, string>) {
  const byPath: Record<string, string> = {};
  const general: string[] = [];

  for (const [path, msg] of Object.entries(inlineInvalid)) {
    if (msg) byPath[path] = msg;
  }
  for (const raw of messages) {
    const match = /^(\$[^：]+)：(.+)$/.exec(raw);
    if (match) {
      const [, path, text] = match;
      // Map array element errors like $.nested.ids[0] to their field path $.nested.ids
      const basePath = path.replace(/\[\d+].*$/, '');
      if (!byPath[path]) byPath[path] = text;
      if (basePath !== path && !byPath[basePath]) byPath[basePath] = `${path.slice(basePath.length)} ${text}`;
    } else if (raw) {
      general.push(raw);
    }
  }
  return { byPath, general };
}

function elapsed(receipt?: McpWorkspaceTestReceipt | null) {
  if (!receipt?.startedAt || !receipt.completedAt) return null;
  const n = Date.parse(receipt.completedAt) - Date.parse(receipt.startedAt);
  return Number.isFinite(n) && n >= 0 ? `${n} ms` : null;
}

function receiptOutcome(receipt: McpWorkspaceTestReceipt | null, unknownTest: boolean) {
  if (!receipt) {
    return unknownTest
      ? { label: '结果未知', tone: 'warn' as const }
      : { label: '调试记录', tone: 'neutral' as const };
  }
  if (receipt.state === 'unknown') return { label: '结果未知', tone: 'warn' as const };
  if (receipt.state === 'failed') return { label: '调用被拒绝', tone: 'error' as const };
  if (receipt.result?.isError) return { label: '工具执行失败', tone: 'error' as const };
  if (receipt.result) return { label: '已返回', tone: 'ok' as const };
  return { label: '已完成', tone: 'neutral' as const };
}

export function McpDebugPage({
  active, detail, tools, selected, onSelect, inputSchema, enabled, busy, busyLabel, dirty, locked, error,
  onTest, onResetUnknownTest, onReconcileUnconfirmed, hasUnconfirmedKey, onExample, onGenerate,
  receipt, history, onReadOperation, historyError, unknownTest,
}: Props) {
  const [args, setArgs] = useState<Record<string, McpJson>>({});
  const [invalid, setInvalid] = useState<Record<string, string>>({});
  const [submittedErrors, setSubmittedErrors] = useState<string[]>([]);
  const [resultTab, setResultTab] = useState<'result' | 'request' | 'history'>('result');
  const [copied, setCopied] = useState(false);
  const copyTimer = useRef<number | null>(null);
  useEffect(() => () => {
    if (copyTimer.current !== null) window.clearTimeout(copyTimer.current);
  }, []);
  const tool = tools.find(item => item.name === selected);
  const canTest = !!detail?.capabilities.test && !!tool && enabled && !dirty && !locked && !unknownTest;
  const sending = busy && busyLabel === '调用工具';
  const current = detail?.draft.configurationDigest;
  const stale =
    dirty ||
    (!!receipt &&
      (receipt.tool !== selected ||
        receipt.configurationDigest !== current ||
        receipt.outdated));
  const handleArgsChange = (next: Record<string, McpJson>) => {
    setArgs(next);
    if (submittedErrors.length) {
      setSubmittedErrors(validateArguments(inputSchema, next));
    }
    if (unknownTest) {
      onResetUnknownTest?.();
    }
  };

  const send = () => {
    const schemaErrors = validateArguments(inputSchema, args);
    const inlineErrors = Object.values(invalid).filter(Boolean);
    setSubmittedErrors(schemaErrors);
    if (!schemaErrors.length && !inlineErrors.length) {
      setResultTab('result');
      onTest(args);
    }
  };

  const { byPath: fieldErrors, general: generalFormErrors } = parseFieldErrors(
    submittedErrors,
    invalid,
  );

  const outcome = receiptOutcome(receipt, unknownTest);
  const durationText = elapsed(receipt);

  const copyPayload = () => {
    const payload =
      resultTab === 'result'
        ? receipt?.result
          ? pretty(receipt.result)
          : ''
        : resultTab === 'request' && receipt
          ? pretty({
              operationId: receipt.operationId,
              tool: receipt.tool,
              arguments: receipt.arguments,
              configurationRevision: receipt.configurationRevision,
              configurationDigest: receipt.configurationDigest,
              catalogHash: receipt.catalogHash,
              startedAt: receipt.startedAt,
              completedAt: receipt.completedAt,
            })
          : '';
    if (!payload || !navigator.clipboard) return;
    void navigator.clipboard.writeText(payload).then(() => {
      setCopied(true);
      if (copyTimer.current !== null) window.clearTimeout(copyTimer.current);
      copyTimer.current = window.setTimeout(() => {
        setCopied(false);
        copyTimer.current = null;
      }, 1600);
    }).catch(() => {
      setCopied(false);
    });
  };

  return (
    <section hidden={!active} className="mcp-debug-page" aria-label="MCP 真实调试">
      <section className="mcp-pane mcp-request-pane" aria-label="调试请求">
        <header className="mcp-pane-header">
          <div className="mcp-pane-title">
            <Terminal aria-hidden="true" />
            <h2>请求</h2>
          </div>
          {tool && (
            <div className="mcp-debug-controls">
              <Select
                className="mcp-debug-tool-select"
                disabled={busy}
                aria-label="当前调试工具"
                value={selected}
                onValueChange={onSelect}
              >
                {tools.map((t) => (
                  <option key={t.name} value={t.name}>
                    {t.title || t.name}
                  </option>
                ))}
              </Select>
              <Button
                variant="ghost"
                className="mcp-send-request"
                size="sm"
                loading={sending}
                loadingLabel="调用中…"
                disabled={!canTest || busy}
                onClick={send}
              >
                <Play aria-hidden="true" />
                {unknownTest ? '待核对原请求' : '发送请求'}
              </Button>
            </div>
          )}
        </header>

        <div className="mcp-pane-scroll">
          {!tool ? (
            <div className="mcp-debug-empty">
              <span className="mcp-debug-empty__icon" aria-hidden="true">
                <Terminal />
              </span>
              <strong>返回配置，添加或连接工具后再调试</strong>
            </div>
          ) : (
            <div className="mcp-debug-params">
              {(dirty || !enabled) && (
                <div className="mcp-inline-notice" data-tone={dirty ? 'warn' : 'neutral'}>
                  <AlertCircle aria-hidden="true" />
                  <span>{dirty ? '请先保存草稿' : '请先启用并保存该工具'}</span>
                </div>
              )}

              <SchemaForm
                schema={inputSchema}
                value={args}
                fieldErrors={fieldErrors}
                onChange={handleArgsChange}
                onInvalid={(path, err) =>
                  setInvalid((prev) => ({
                    ...Object.fromEntries(
                      Object.entries(prev).filter(
                        ([key]) => key !== path && !key.startsWith(path + '.'),
                      ),
                    ),
                    [path]: err,
                  }))
                }
                disabled={busy || locked}
              />

              {generalFormErrors.map((v, i) => (
                <ErrorMessage key={i} message={v} />
              ))}
            </div>
          )}

          {error && <ErrorMessage message={error} />}

          {unknownTest && (
            <div className="mcp-inline-notice" data-tone="warn">
              <AlertCircle aria-hidden="true" />
              <span>结果未知，不会自动重发</span>
              <div className="mcp-notice-actions">
                {receipt?.operationId ? (
                  <Button
                    size="sm"
                    disabled={busy}
                    onClick={() => onReadOperation(receipt.operationId)}
                  >
                    核对原请求
                  </Button>
                ) : (
                  hasUnconfirmedKey &&
                  onReconcileUnconfirmed && (
                    <Button size="sm" disabled={busy} onClick={onReconcileUnconfirmed}>
                      按原请求编号核对
                    </Button>
                  )
                )}
                {onResetUnknownTest && (
                  <Button
                    size="sm"
                    variant="ghost"
                    disabled={busy}
                    onClick={onResetUnknownTest}
                  >
                    <RotateCcw aria-hidden="true" />
                    重新发起
                  </Button>
                )}
              </div>
            </div>
          )}
        </div>
      </section>
      <section className="mcp-pane mcp-debug-result" aria-label="调试结果">
        <div className="mcp-result-toolbar mcp-pane-header">
          <div className="segment" role="tablist" aria-label="调试证据">
            {(['result', 'request', 'history'] as const).map((tab) => (
              <button
                type="button"
                key={tab}
                role="tab"
                aria-selected={resultTab === tab}
                className={resultTab === tab ? 'active' : ''}
                onClick={() => setResultTab(tab)}
              >
                {tab === 'result' ? '返回内容' : tab === 'request' ? '请求详情' : '历史'}
              </button>
            ))}
          </div>
          {((resultTab === 'result' && receipt?.result) ||
            (resultTab === 'request' && receipt)) && (
            <Button variant="ghost" size="sm" onClick={copyPayload}>
              {copied ? <Check aria-hidden="true" /> : <Copy aria-hidden="true" />}
              {copied ? '已复制' : '复制'}
            </Button>
          )}
        </div>
        <div className="mcp-pane-scroll">
          {(receipt || unknownTest) && !sending && (
            <div className="mcp-result-head">
              <div className="mcp-result-status">
                <span className="mcp-outcome-pill" data-tone={outcome.tone}>
                  {outcome.label}
                </span>
                {durationText && <span className="mcp-duration">{durationText}</span>}
                {stale && <span className="mcp-stale-pill">旧配置</span>}
                {receipt?.errorCode && receipt.state === 'failed' && (
                  <span className="mcp-empty-note">{receipt.errorCode === 'MCP_RATE_LIMITED'
                    ? '已达到 MCP 网关每秒请求上限，请稍后重试。' : serviceUnavailable}</span>
                )}
              </div>
              {receipt?.state === 'completed' && !receipt.result?.isError && (
                <div className="mcp-result-actions">
                  <Button
                    size="sm"
                    variant="outline"
                    disabled={busy || stale || !detail?.capabilities.saveExample || locked}
                    onClick={onExample}
                  >
                    保存为返回示例
                  </Button>
                  <Button
                    size="sm"
                    variant="outline"
                    disabled={
                      busy || stale || !detail?.capabilities.generateOutput || locked
                    }
                    onClick={onGenerate}
                  >
                    <Sparkles aria-hidden="true" />
                    生成出参结构
                  </Button>
                </div>
              )}
            </div>
          )}
          {sending ? (
            <div className="mcp-debug-empty" role="status">正在等待工具响应…</div>
          ) : resultTab === 'result' ? (
            receipt?.result ? (
              <pre className="mcp-json">{pretty(receipt.result)}</pre>
            ) : (
              <div className="mcp-debug-empty">
                <span className="mcp-debug-empty__icon" aria-hidden="true"><Terminal /></span>
                <strong>{receipt || unknownTest || error ? '尚未收到结果' : '发送请求后在这里查看响应'}</strong>
              </div>
            )
          ) : resultTab === 'request' ? (
            receipt ? (
              <pre className="mcp-json">
                {pretty({
                  operationId: receipt.operationId,
                  tool: receipt.tool,
                  arguments: receipt.arguments,
                  configurationRevision: receipt.configurationRevision,
                  configurationDigest: receipt.configurationDigest,
                  catalogHash: receipt.catalogHash,
                  startedAt: receipt.startedAt,
                  completedAt: receipt.completedAt,
                })}
              </pre>
            ) : (
              <p className="mcp-empty-note">暂无请求详情</p>
            )
          ) : (
            <div className="mcp-history-panel">
              {historyError && <ErrorMessage message={historyError} />}
              {history.length === 0 ? (
                <p className="mcp-empty-note">暂无调试记录</p>
              ) : (
                <ul className="mcp-history-list">
                  {history.map((item) => {
                    const itemState = receiptOutcome(item, false);
                    return (
                      <li key={item.operationId}>
                        <span
                          className="mcp-history-dot"
                          data-tone={itemState.tone}
                          aria-hidden="true"
                        />
                        <code className="mcp-history-tool">{item.tool}</code>
                        <span className="mcp-history-state">{itemState.label}</span>
                        <Button
                          size="sm"
                          variant="ghost"
                          disabled={busy}
                          onClick={() => { setResultTab('result'); onReadOperation(item.operationId); }}
                        >
                          查看
                        </Button>
                      </li>
                    );
                  })}
                </ul>
              )}
            </div>
          )}
        </div>
      </section>
    </section>
  );
}
