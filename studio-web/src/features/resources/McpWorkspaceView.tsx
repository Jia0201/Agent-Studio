import { useEffect, useState } from 'react';
import {
  AlertCircle,
  ArrowLeft,
  Check,
  ChevronRight,
  Copy,
  Download,
  Globe,
  History,
  KeyRound,
  Play,
  PlugZap,
  Plus,
  RefreshCw,
  RotateCcw,
  Save,
  Search,
  SlidersHorizontal,
  Sparkles,
  Terminal,
  Trash2,
  Wrench,
} from 'lucide-react';
import type {
  McpAuthentication,
  McpHttpToolDraft,
  McpJson,
  McpOutputCandidate,
  McpSchema,
  McpToolCatalog,
  McpWorkspaceConfiguration,
  McpWorkspaceDetail,
  McpWorkspaceTestReceipt,
} from '@agent-studio/contracts/mcp/workspace';
import {
  Button,
  Dialog,
  DialogContent,
  DialogDescription,
  DialogTitle,
  ErrorMessage,
  Field,
  Input,
  Select,
  Textarea,
} from '@/shared/ui';
import { formatDate, pretty } from '@/shared/api/client';
import { serviceUnavailable } from '@/shared/api/errorMessage';
import { ResizableSplit } from './ResizableSplit';
import { JsonValueEditor, SchemaDefinition, SchemaForm } from './SchemaForm';
import { validateArguments } from './lib/schemaValues';
import type { McpCredentialOption } from './api/mcpApi';

const objectSchema: McpSchema = { type: 'object', properties: {}, required: [] };

export const mcpConnectionLabel = {
  not_checked: '未检测',
  connected: '连接成功',
  failed: '连接失败',
  configuration_validated: '配置已校验',
};

const configurationStatus = {
  draft: '草稿',
  published: '已发布',
  modified: '有未发布修改',
};

const authTypeLabel: Record<McpAuthentication['type'], string> = {
  none: '无鉴权',
  bearer: 'Bearer',
  header: 'Header',
};

export function validMcpAddress(value: string) {
  try {
    const url = new URL(value);
    return (
      ['http:', 'https:'].includes(url.protocol) && !url.username && !url.password && !url.hash
    );
  } catch {
    return false;
  }
}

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

function Authentication({
  value = { type: 'none' },
  onChange,
  disabled,
  credentials = [],
}: {
  value?: McpAuthentication;
  onChange: (value: McpAuthentication) => void;
  disabled: boolean;
  credentials?: McpCredentialOption[];
}) {
  const selected =
    value.type === 'none' ? '' : value.credentialRef.id + ':' + value.credentialRef.revision;

  return (
    <details className="mcp-disclosure">
      <summary>
        <ChevronRight aria-hidden="true" />
        <KeyRound className="mcp-disclosure-icon" aria-hidden="true" />
        <span>鉴权与凭据</span>
        <span className="mcp-summary-pill" data-active={value.type !== 'none'}>
          {authTypeLabel[value.type]}
        </span>
      </summary>
      <div className="mcp-disclosure-body">
        <div className="mcp-form-row">
          <Field label="鉴权方式">
            <Select
              aria-label="MCP 鉴权方式"
              disabled={disabled}
              value={value.type}
              onValueChange={(type) =>
                onChange(
                  type === 'none'
                    ? { type: 'none' }
                    : type === 'bearer'
                      ? { type: 'bearer', credentialRef: { id: '', revision: '' } }
                      : { type: 'header', headerName: '', credentialRef: { id: '', revision: '' } },
                )
              }
            >
              <option value="none">无鉴权</option>
              <option value="bearer">Bearer 凭据</option>
              <option value="header">Header 凭据</option>
            </Select>
          </Field>
          {value.type !== 'none' && (
            <Field label="已授权凭据">
              <Select
                aria-label="MCP 已授权凭据"
                disabled={disabled || !credentials.length}
                value={selected}
                onValueChange={(key) => {
                  const option = credentials.find((c) => c.id + ':' + c.revision === key);
                  if (option) {
                    onChange({
                      ...value,
                      credentialRef: { id: option.id, revision: option.revision },
                    });
                  }
                }}
              >
                <option value="">{credentials.length ? '选择凭据' : '暂无可用凭据'}</option>
                {selected && !credentials.some((c) => c.id + ':' + c.revision === selected) && (
                  <option value={selected} disabled>
                    当前固定凭据版本
                  </option>
                )}
                {credentials.map((c) => (
                  <option
                    key={c.id + ':' + c.revision}
                    value={c.id + ':' + c.revision}
                    disabled={c.revoked}
                  >
                    {c.name} · {c.mask} · v{c.revision}
                    {c.revoked ? ' · 已撤销' : ''}
                  </option>
                ))}
              </Select>
            </Field>
          )}
        </div>
        {value.type === 'header' && (
          <Field label="请求头名称">
            <Input
              disabled={disabled}
              placeholder="X-API-Key"
              value={value.headerName}
              onChange={(e) => onChange({ ...value, headerName: e.target.value })}
            />
          </Field>
        )}
      </div>
    </details>
  );
}

function StatusCodes({
  value,
  onChange,
  onInvalid,
  disabled,
}: {
  value: number[];
  onChange: (value: number[]) => void;
  onInvalid: (message: string) => void;
  disabled: boolean;
}) {
  const [text, setText] = useState(value.join(', '));
  const [bad, setBad] = useState(false);
  return (
    <Input
      aria-label="成功 HTTP 状态码"
      aria-invalid={bad || undefined}
      disabled={disabled}
      placeholder="200, 201"
      value={text}
      onChange={(e) => {
        setText(e.target.value);
        const parts = e.target.value.split(',').map((v) => v.trim());
        if (parts.some((v) => !/^\d{3}$/.test(v) || Number(v) < 100 || Number(v) > 599)) {
          setBad(true);
          onInvalid('请填写有效 HTTP 状态码，用逗号分隔');
          return;
        }
        setBad(false);
        onInvalid('');
        onChange(parts.map(Number));
      }}
    />
  );
}

function HttpRequest({
  tool,
  onChange,
  disabled,
  credentials,
  onInvalid,
}: {
  tool: McpHttpToolDraft;
  onChange: (tool: McpHttpToolDraft) => void;
  disabled: boolean;
  credentials: McpCredentialOption[];
  onInvalid: (key: string, message: string) => void;
}) {
  const request = tool.request ?? { method: 'GET' as const, url: '' };
  const mappings = tool.mappings ?? [];
  const assertions = tool.response?.success.assertions ?? [];
  const fields = tool.response?.fields ?? [];

  return (
    <div className="mcp-http-config">
      <div className="mcp-form-row">
        <Field label="工具标识">
          <Input
            aria-label="HTTP 工具标识"
            disabled={disabled}
            value={tool.name}
            onChange={(e) => onChange({ ...tool, name: e.target.value })}
          />
        </Field>
        <Field label="显示名称">
          <Input
            disabled={disabled}
            placeholder="可选"
            value={tool.title ?? ''}
            onChange={(e) => onChange({ ...tool, title: e.target.value })}
          />
        </Field>
      </div>

      <div className="mcp-http-endpoint-row">
        <Field label="方法">
          <Select
            aria-label="HTTP 方法"
            disabled={disabled}
            value={request.method}
            onValueChange={(method) =>
              onChange({ ...tool, request: { ...request, method: method as typeof request.method } })
            }
          >
            {['GET', 'POST', 'PUT', 'PATCH', 'DELETE', 'HEAD'].map((method) => (
              <option key={method} value={method}>
                {method}
              </option>
            ))}
          </Select>
        </Field>
        <Field label="接口地址">
          <Input
            aria-label="HTTP 工具地址"
            disabled={disabled}
            value={request.url}
            placeholder="https://api.example.com/orders/{orderId}"
            onChange={(e) => onChange({ ...tool, request: { ...request, url: e.target.value } })}
          />
        </Field>
      </div>

      <Field label="说明">
        <Textarea
          rows={2}
          disabled={disabled}
          placeholder="工具用途（可选）"
          value={tool.description ?? ''}
          onChange={(e) => onChange({ ...tool, description: e.target.value })}
        />
      </Field>

      <details className="mcp-disclosure">
        <summary>
          <ChevronRight aria-hidden="true" />
          <span>参数映射</span>
          <span className="mcp-count-pill">{mappings.length}</span>
        </summary>
        <div className="mcp-disclosure-body">
          {mappings.map((mapping, i) => (
            <div className="mcp-mapping-row" key={i}>
              <Input
                aria-label={`映射 ${i + 1} 输入路径`}
                disabled={disabled}
                placeholder="/order/id"
                value={mapping.from}
                onChange={(e) =>
                  onChange({
                    ...tool,
                    mappings: mappings.map((v, j) => (i === j ? { ...v, from: e.target.value } : v)),
                  })
                }
              />
              <Select
                aria-label={`映射 ${i + 1} 位置`}
                disabled={disabled}
                value={mapping.in}
                onValueChange={(location) =>
                  onChange({
                    ...tool,
                    mappings: mappings.map((v, j) =>
                      i === j ? { ...v, in: location as typeof v.in } : v,
                    ),
                  })
                }
              >
                {['path', 'query', 'header', 'body'].map((v) => (
                  <option key={v} value={v}>
                    {v}
                  </option>
                ))}
              </Select>
              <Input
                aria-label={`映射 ${i + 1} 目标`}
                disabled={disabled}
                placeholder="目标字段"
                value={mapping.target}
                onChange={(e) =>
                  onChange({
                    ...tool,
                    mappings: mappings.map((v, j) =>
                      i === j ? { ...v, target: e.target.value } : v,
                    ),
                  })
                }
              />
              <Button
                size="icon"
                variant="ghost"
                aria-label={`移除映射 ${i + 1}`}
                disabled={disabled}
                onClick={() => onChange({ ...tool, mappings: mappings.filter((_, j) => j !== i) })}
              >
                <Trash2 />
              </Button>
            </div>
          ))}
          <Button
            size="sm"
            disabled={disabled}
            onClick={() =>
              onChange({ ...tool, mappings: [...mappings, { from: '', in: 'query', target: '' }] })
            }
          >
            <Plus />
            添加映射
          </Button>
        </div>
      </details>

      <details className="mcp-disclosure">
        <summary>
          <ChevronRight aria-hidden="true" />
          <span>返回与成功条件</span>
          <span className="mcp-count-pill">{assertions.length + fields.length}</span>
        </summary>
        <div className="mcp-disclosure-body">
          <Field label="成功 HTTP 状态码">
            <StatusCodes
              value={tool.response?.success.statusCodes ?? [200]}
              disabled={disabled}
              onInvalid={(message) => onInvalid('statusCodes', message)}
              onChange={(statusCodes) =>
                onChange({
                  ...tool,
                  response: {
                    ...tool.response,
                    success: {
                      ...tool.response?.success,
                      assertions,
                      statusCodes,
                    },
                  },
                })
              }
            />
          </Field>

          {assertions.map((assertion, i) => (
            <div className="mcp-assertion-item" key={i}>
              <div className="mcp-mapping-row mcp-mapping-row--3">
                <Input
                  aria-label={`成功条件 ${i + 1} 路径`}
                  placeholder="/code"
                  value={assertion.from}
                  disabled={disabled}
                  onChange={(e) =>
                    onChange({
                      ...tool,
                      response: {
                        ...tool.response,
                        success: {
                          statusCodes: tool.response?.success.statusCodes ?? [200],
                          assertions: assertions.map((a, j) =>
                            i === j ? { ...a, from: e.target.value } : a,
                          ),
                        },
                      },
                    })
                  }
                />
                <Select
                  aria-label={`成功条件 ${i + 1} 判断`}
                  value={assertion.operator}
                  disabled={disabled}
                  onValueChange={(operator) =>
                    onChange({
                      ...tool,
                      response: {
                        ...tool.response,
                        success: {
                          statusCodes: tool.response?.success.statusCodes ?? [200],
                          assertions: assertions.map((a, j) =>
                            i === j ? { ...a, operator: operator as 'exists' | 'equals' } : a,
                          ),
                        },
                      },
                    })
                  }
                >
                  <option value="exists">存在</option>
                  <option value="equals">等于</option>
                </Select>
                <Button
                  size="icon"
                  variant="ghost"
                  aria-label={`移除成功条件 ${i + 1}`}
                  disabled={disabled}
                  onClick={() =>
                    onChange({
                      ...tool,
                      response: {
                        ...tool.response,
                        success: {
                          statusCodes: tool.response?.success.statusCodes ?? [200],
                          assertions: assertions.filter((_, j) => j !== i),
                        },
                      },
                    })
                  }
                >
                  <Trash2 />
                </Button>
              </div>
              {assertion.operator === 'equals' && (
                <JsonValueEditor
                  label={`成功条件 ${i + 1} 比较值（JSON）`}
                  value={assertion.value}
                  readOnly={disabled}
                  onInvalid={(message) => onInvalid('assertion:' + i, message)}
                  onChange={(value) =>
                    onChange({
                      ...tool,
                      response: {
                        ...tool.response,
                        success: {
                          statusCodes: tool.response?.success.statusCodes ?? [200],
                          assertions: assertions.map((a, j) => (i === j ? { ...a, value } : a)),
                        },
                      },
                    })
                  }
                />
              )}
            </div>
          ))}

          {fields.map((field, i) => (
            <div className="mcp-mapping-row mcp-mapping-row--3" key={i}>
              <Input
                aria-label={`返回字段 ${i + 1} 名称`}
                placeholder="输出名"
                disabled={disabled}
                value={field.name}
                onChange={(e) =>
                  onChange({
                    ...tool,
                    response: {
                      ...tool.response!,
                      fields: fields.map((v, j) => (i === j ? { ...v, name: e.target.value } : v)),
                    },
                  })
                }
              />
              <Input
                aria-label={`返回字段 ${i + 1} 来源`}
                placeholder="/data/id"
                disabled={disabled}
                value={field.from}
                onChange={(e) =>
                  onChange({
                    ...tool,
                    response: {
                      ...tool.response!,
                      fields: fields.map((v, j) => (i === j ? { ...v, from: e.target.value } : v)),
                    },
                  })
                }
              />
              <Button
                size="icon"
                variant="ghost"
                aria-label={`移除返回字段 ${i + 1}`}
                disabled={disabled}
                onClick={() =>
                  onChange({
                    ...tool,
                    response: {
                      ...tool.response!,
                      fields: fields.filter((_, j) => j !== i),
                    },
                  })
                }
              >
                <Trash2 />
              </Button>
            </div>
          ))}

          <div className="mcp-inline-actions">
            <Button
              size="sm"
              disabled={disabled}
              onClick={() =>
                onChange({
                  ...tool,
                  response: {
                    ...tool.response,
                    success: {
                      statusCodes: tool.response?.success.statusCodes ?? [200],
                      assertions: [...assertions, { from: '', operator: 'exists' }],
                    },
                  },
                })
              }
            >
              <Plus />
              成功条件
            </Button>
            <Button
              size="sm"
              disabled={disabled}
              onClick={() =>
                onChange({
                  ...tool,
                  response: {
                    success: tool.response?.success ?? { statusCodes: [200], assertions: [] },
                    fields: [...fields, { name: '', from: '' }],
                  },
                })
              }
            >
              <Plus />
              返回字段
            </Button>
          </div>
        </div>
      </details>

      <Authentication
        credentials={credentials}
        disabled={disabled}
        value={tool.authentication}
        onChange={(authentication) => onChange({ ...tool, authentication })}
      />

      <details className="mcp-disclosure">
        <summary>
          <ChevronRight aria-hidden="true" />
          <span>超时设置</span>
          {request.timeoutMs ? <span className="mcp-summary-pill">{request.timeoutMs} ms</span> : null}
        </summary>
        <div className="mcp-disclosure-body">
          <Field label="超时（毫秒）">
            <Input
              type="number"
              disabled={disabled}
              placeholder="10000"
              value={request.timeoutMs ?? ''}
              onChange={(e) =>
                onChange({
                  ...tool,
                  request: {
                    ...request,
                    timeoutMs: e.target.value === '' ? undefined : Number(e.target.value),
                  },
                })
              }
            />
          </Field>
        </div>
      </details>
    </div>
  );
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

export function McpWorkspaceView({
  configuration,
  onChange,
  detail,
  catalog,
  selected,
  onSelect,
  onBack,
  onSave,
  onDiscover,
  onTest,
  onResetUnknownTest,
  onReconcileUnconfirmed,
  hasUnconfirmedKey,
  onExample,
  onGenerate,
  onCandidateApply,
  onCandidateClose,
  onVersions,
  onExport,
  onPublish,
  busy,
  busyLabel = '',
  dirty,
  unknown,
  unknownTest,
  error,
  errorArea = 'workspace',
  message,
  receipt,
  history,
  onReadOperation,
  candidate,
  readOnly = false,
  onEdit,
  credentials,
  historicalVersion,
  onInvalidConfiguration,
  historyError,
}: {
  configuration: McpWorkspaceConfiguration;
  onChange: (value: McpWorkspaceConfiguration) => void;
  detail?: McpWorkspaceDetail;
  catalog: McpToolCatalog | null;
  selected: string;
  onSelect: (name: string) => void;
  onBack: () => void;
  onSave: () => void;
  onDiscover: () => void;
  onTest: (args: Record<string, McpJson>) => void;
  onResetUnknownTest?: () => void;
  onReconcileUnconfirmed?: () => void;
  hasUnconfirmedKey?: boolean;
  onExample: () => void;
  onGenerate: () => void;
  onCandidateApply: (schema: McpSchema) => void;
  onCandidateClose: () => void;
  onVersions: () => void;
  onExport: () => void;
  onPublish: () => void;
  busy: boolean;
  busyLabel?: string;
  dirty: boolean;
  unknown: boolean;
  unknownTest: boolean;
  error: string;
  errorArea?: 'workspace' | 'discover' | 'debug';
  message: string;
  receipt: McpWorkspaceTestReceipt | null;
  history: McpWorkspaceTestReceipt[];
  onReadOperation: (id: string) => void;
  candidate: McpOutputCandidate | null;
  readOnly?: boolean;
  onEdit: () => void;
  credentials: McpCredentialOption[];
  historicalVersion?: string;
  onInvalidConfiguration: (message: string) => void;
  historyError?: string;
}) {
  const [args, setArgs] = useState<Record<string, McpJson>>({});
  const [invalid, setInvalid] = useState<Record<string, string>>({});
  const [submittedErrors, setSubmittedErrors] = useState<string[]>([]);
  const [resultTab, setResultTab] = useState<'result' | 'request' | 'history'>('result');
  const [toolTab, setToolTab] = useState<'request' | 'input' | 'output'>('input');
  const [toolSearch, setToolSearch] = useState('');
  const [copied, setCopied] = useState(false);
  const [newTool, setNewTool] = useState(false);
  const [toolName, setToolName] = useState('');
  const [candidateSchema, setCandidateSchema] = useState<McpSchema>({});
  const [configurationErrors, setConfigurationErrors] = useState<Record<string, string>>({});
  const [candidateError, setCandidateError] = useState('');

  const configInvalid = Object.values(configurationErrors).some(Boolean);
  const configurationIssue = (key: string, nextMessage: string) => {
    const next = { ...configurationErrors, [key]: nextMessage };
    setConfigurationErrors(next);
    onInvalidConfiguration(Object.values(next).find(Boolean) ?? '');
  };

  const remote = configuration.sourceType === 'remote_mcp';

  useEffect(() => {
    setArgs({});
    setInvalid({});
    setSubmittedErrors([]);
  }, [selected, detail?.workspace.id]);

  useEffect(() => {
    setToolTab(remote ? 'input' : 'request');
  }, [remote]);

  useEffect(() => {
    setCandidateSchema(candidate?.schema ?? {});
    setCandidateError('');
  }, [candidate]);

  // Unknown test should never lock the configuration pane; user can edit or start a fresh test.
  const locked = busy || unknown || readOnly;
  const httpTools = remote ? [] : configuration.tools;
  const tools = remote ? (catalog?.tools ?? []) : httpTools;
  const tool = tools.find((t) => t.name === selected);
  const httpTool = httpTools.find((t) => t.name === selected);
  const enabled = configuration.tools.some((t) => t.name === selected && t.enabled);
  const enabledCount = tools.filter((t) =>
    configuration.tools.some((v) => v.name === t.name && v.enabled),
  ).length;
  const inputSchema = tool?.inputSchema ?? objectSchema;
  const outputSchema = tool?.outputSchema;
  const current = detail?.draft.configurationDigest;
  const stale =
    dirty ||
    (!!receipt &&
      (receipt.tool !== selected ||
        receipt.configurationDigest !== current ||
        receipt.outdated));
  const canTest =
    !!detail &&
    detail.capabilities.test &&
    !dirty &&
    !unknown &&
    !unknownTest &&
    !readOnly &&
    !configInvalid &&
    enabled &&
    !!tool;

  const filteredTools = toolSearch.trim()
    ? tools.filter((t) => {
        const keyword = toolSearch.trim().toLowerCase();
        return (
          t.name.toLowerCase().includes(keyword) ||
          (t.title ?? '').toLowerCase().includes(keyword)
        );
      })
    : tools;

  const changeHttp = (next: McpHttpToolDraft) => {
    if (configuration.sourceType === 'http') {
      onChange({
        ...configuration,
        tools: configuration.tools.map((t) => (t === httpTool ? next : t)),
      });
    }
    if (next.name !== selected) onSelect(next.name);
  };

  const toggleTool = (name: string, checked: boolean) => {
    if (configuration.sourceType === 'remote_mcp') {
      const previous = configuration.tools.find((t) => t.name === name);
      onChange({
        ...configuration,
        tools: previous
          ? configuration.tools.map((t) => (t.name === name ? { ...t, enabled: checked } : t))
          : [...configuration.tools, { name, enabled: checked }],
      });
    } else {
      onChange({
        ...configuration,
        tools: configuration.tools.map((t) => (t.name === name ? { ...t, enabled: checked } : t)),
      });
    }
  };

  const handleArgsChange = (next: Record<string, McpJson>) => {
    setArgs(next);
    if (submittedErrors.length) {
      setSubmittedErrors(validateArguments(inputSchema, next));
    }
    if (unknownTest) {
      onResetUnknownTest?.();
    }
  };

  const handleSelectTool = (name: string) => {
    if (unknownTest && name !== selected) {
      onResetUnknownTest?.();
    }
    onSelect(name);
  };

  const send = () => {
    const schemaErrors = validateArguments(inputSchema, args);
    const inlineErrors = Object.values(invalid).filter(Boolean);
    setSubmittedErrors(schemaErrors);
    if (!schemaErrors.length && !inlineErrors.length) {
      onTest(args);
    }
  };

  const { byPath: fieldErrors, general: generalFormErrors } = parseFieldErrors(
    submittedErrors,
    invalid,
  );

  const statusTone = historicalVersion
    ? 'history'
    : dirty
      ? 'modified'
      : detail?.workspace.status ?? 'draft';
  const statusText = historicalVersion
    ? `历史版本 v${historicalVersion}`
    : dirty
      ? '未保存'
      : detail
        ? configurationStatus[detail.workspace.status]
        : '新草稿';

  const connection = detail?.workspace.connection;
  const connectionState =
    connection?.outdated || dirty ? 'outdated' : connection?.status ?? 'not_checked';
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
      window.setTimeout(() => setCopied(false), 1600);
    });
  };

  const displayName = configuration.name || '新建 MCP';
  const isDiscovering = busy && busyLabel === '连接并读取工具';
  const headerMessage =
    !busy && message && message !== '工具目录已更新' ? message : '';

  return (
    <section className="rw-workspace mcp-detail" aria-label="MCP 配置与调试">
      <header className="rw-workspace-header mcp-detail-header">
        <div className="mcp-detail-identity">
          <Button variant="ghost" className="mcp-back-btn" onClick={onBack}>
            <ArrowLeft />
            <span>返回</span>
          </Button>
          <span className="mcp-detail-divider" aria-hidden="true" />
          <span
            className="studio-application-icon mcp-detail-icon"
            data-source={configuration.sourceType}
            aria-hidden="true"
          >
            {remote ? <PlugZap /> : <Globe />}
          </span>
          <h1 title={displayName}>{displayName}</h1>
          <span className="mcp-status-pill" data-tone={statusTone}>
            {statusText}
          </span>
          {!historicalVersion && detail?.workspace.publishedVersion && (
            <span className="mcp-version">v{detail.workspace.publishedVersion}</span>
          )}
          {headerMessage && (
            <span className="mcp-header-status" role="status">
              <Check aria-hidden="true" />
              {headerMessage}
            </span>
          )}
        </div>

        <div className="mcp-detail-actions">
          <Button variant="outline" disabled={busy || dirty || !detail} onClick={onExport}>
            <Download />
            <span>导出</span>
          </Button>
          <Button variant="outline" onClick={onVersions}>
            <History />
            <span>版本</span>
          </Button>
          <span className="mcp-detail-divider" aria-hidden="true" />
          {readOnly ? (
            <Button variant="default" onClick={onEdit}>
              {historicalVersion ? '返回草稿' : '编辑'}
            </Button>
          ) : (
            <>
              <Button
                variant="outline"
                loading={busy && busyLabel === '保存草稿'}
                loadingLabel="保存中…"
                disabled={busy || configInvalid || (!dirty && !unknown)}
                onClick={onSave}
              >
                <Save />
                <span>{unknown ? '核对原操作' : '保存草稿'}</span>
              </Button>
              <Button
                variant="default"
                disabled={locked || dirty || configInvalid || !detail?.capabilities.publish}
                onClick={onPublish}
              >
                发布
              </Button>
            </>
          )}
        </div>
      </header>

      {error && errorArea === 'workspace' && (
        <div className="mcp-workspace-error">
          <ErrorMessage message={error} />
        </div>
      )}

      <ResizableSplit
        label="调整 MCP 配置与调试宽度"
        initial={50}
        min={34}
        max={66}
        left={
          <div className="mcp-pane mcp-config-pane" aria-label="MCP 配置">
            <header className="mcp-pane-header">
              <div className="mcp-pane-title">
                <SlidersHorizontal aria-hidden="true" />
                <h2>配置</h2>
              </div>
              <span className="mcp-protocol-tag">
                {remote ? 'Streamable HTTP' : 'HTTP API'}
              </span>
            </header>

            <div className="mcp-pane-scroll">
              <section className="mcp-panel-section">
                {!detail && (
                  <div className="segment mcp-source-switch" role="group" aria-label="接入方式">
                    <button
                      type="button"
                      aria-pressed={remote}
                      className={remote ? 'active' : ''}
                      disabled={locked}
                      onClick={() =>
                        onChange({ name: configuration.name, sourceType: 'remote_mcp', tools: [] })
                      }
                    >
                      <PlugZap aria-hidden="true" />
                      已有 MCP
                    </button>
                    <button
                      type="button"
                      aria-pressed={!remote}
                      className={!remote ? 'active' : ''}
                      disabled={locked}
                      onClick={() =>
                        onChange({ name: configuration.name, sourceType: 'http', tools: [] })
                      }
                    >
                      <Globe aria-hidden="true" />
                      HTTP API 封装
                    </button>
                  </div>
                )}

                <div className="mcp-form-stack">
                  <Field label="名称">
                    <Input
                      aria-label="MCP 名称"
                      placeholder="输入 MCP 名称"
                      value={configuration.name}
                      maxLength={80}
                      disabled={locked}
                      onChange={(e) => onChange({ ...configuration, name: e.target.value })}
                    />
                  </Field>

                  {remote && (
                    <Field label="服务地址">
                      <Input
                        aria-label="MCP 服务地址"
                        disabled={locked}
                        value={configuration.connection?.url ?? ''}
                        placeholder="https://example.com/mcp"
                        onChange={(e) =>
                          onChange({
                            ...configuration,
                            connection: { url: e.target.value, transport: 'streamable-http' },
                          })
                        }
                      />
                    </Field>
                  )}
                </div>

                {remote && (
                  <>
                    <Authentication
                      credentials={credentials}
                      value={configuration.authentication}
                      disabled={locked}
                      onChange={(authentication) => onChange({ ...configuration, authentication })}
                    />

                    <div className="mcp-connect-bar">
                      {validMcpAddress(configuration.connection?.url ?? '') && (
                        <Button
                          size="sm"
                          loading={isDiscovering}
                          loadingLabel="读取中…"
                          disabled={locked || dirty || !detail?.capabilities.discover}
                          onClick={onDiscover}
                        >
                          <RefreshCw />
                          连接并读取工具
                        </Button>
                      )}
                      {isDiscovering ? (
                        <span className="mcp-conn-status" role="status">
                          正在连接并读取工具…
                        </span>
                      ) : (
                        connection && (
                          <span className="mcp-conn-status" data-state={connectionState}>
                            <i aria-hidden="true" />
                            <span>
                              {mcpConnectionLabel[connection.status]}
                              {connection.outdated || dirty ? ' · 旧配置' : ''}
                            </span>
                            {connection.observedAt && (
                              <time dateTime={connection.observedAt}>
                                {formatDate(connection.observedAt)}
                              </time>
                            )}
                          </span>
                        )
                      )}
                      {!isDiscovering && message === '工具目录已更新' && (
                        <span className="mcp-conn-updated" role="status">
                          已更新
                        </span>
                      )}
                      {dirty && validMcpAddress(configuration.connection?.url ?? '') && (
                        <span className="mcp-inline-hint">需先保存草稿</span>
                      )}
                    </div>

                    {error && errorArea === 'discover' && <ErrorMessage message={error} />}
                  </>
                )}
              </section>

              {(remote ? !!catalog : !!configuration.name.trim()) && (
                <section className="mcp-panel-section">
                  <div className="mcp-section-head">
                    <div className="mcp-section-title">
                      <h3>工具</h3>
                      <span className="mcp-count-pill">{tools.length}</span>
                      {tools.length > 0 && (
                        <span className="mcp-enabled-meta">已启用 {enabledCount}</span>
                      )}
                    </div>
                    {!remote && (
                      <Button
                        size="sm"
                        disabled={
                          locked || configuration.tools.length >= (detail?.limits.maxTools ?? 32)
                        }
                        onClick={() => {
                          setNewTool(true);
                          setToolName('');
                        }}
                      >
                        <Plus />
                        新增工具
                      </Button>
                    )}
                  </div>

                  {tools.length > 8 && (
                    <label className="studio-search-field mcp-tool-search">
                      <Search aria-hidden="true" />
                      <Input
                        type="search"
                        aria-label="筛选工具"
                        placeholder="筛选工具…"
                        value={toolSearch}
                        onChange={(e) => setToolSearch(e.target.value)}
                      />
                    </label>
                  )}

                  {tools.length === 0 ? (
                    <div className="mcp-empty-box">
                      <Wrench aria-hidden="true" />
                      <span>{remote ? '暂无工具' : '点击「新增工具」添加 HTTP 接口'}</span>
                    </div>
                  ) : (
                    <div className="mcp-tool-list" role="list" aria-label="工具列表">
                      {filteredTools.map((t) => {
                        const isSelected = t.name === selected;
                        const isEnabled = configuration.tools.some(
                          (v) => v.name === t.name && v.enabled,
                        );
                        const display = t.title || t.name;
                        return (
                          <div
                            key={t.name}
                            role="listitem"
                            className="mcp-tool-item"
                            data-selected={isSelected || undefined}
                          >
                            <button
                              type="button"
                              className="mcp-tool-select"
                              aria-pressed={isSelected}
                              disabled={configInvalid}
                              onClick={() => handleSelectTool(t.name)}
                            >
                              <span className="mcp-tool-select__main">
                                <strong title={display}>{display}</strong>
                                {t.title && t.title !== t.name && (
                                  <code className="mcp-tool-select__id">{t.name}</code>
                                )}
                              </span>
                              {isEnabled && <span className="mcp-tool-enabled-pill">已启用</span>}
                            </button>
                            <label className="mcp-switch-wrap" title={isEnabled ? '已启用' : '未启用'}>
                              <input
                                type="checkbox"
                                role="switch"
                                className="mcp-switch"
                                aria-label={`启用 ${display}`}
                                checked={isEnabled}
                                disabled={locked}
                                onChange={(e) => toggleTool(t.name, e.target.checked)}
                              />
                            </label>
                          </div>
                        );
                      })}
                      {filteredTools.length === 0 && (
                        <p className="mcp-empty-note mcp-empty-note--pad">无匹配工具</p>
                      )}
                    </div>
                  )}
                </section>
              )}

              {tool && (
                <section className="mcp-panel-section mcp-tool-inspector" aria-label="工具详情">
                  <div className="mcp-inspector-head">
                    <div className="mcp-inspector-title">
                      <h3 title={tool.title || selected}>{tool.title || selected}</h3>
                      {tool.title && tool.title !== selected && <code>{selected}</code>}
                    </div>
                    {remote && <span className="mcp-readonly-pill">上游定义只读</span>}
                  </div>

                  {remote && tool.description && <p className="mcp-tool-desc">{tool.description}</p>}

                  <div className="segment mcp-inspector-tabs" role="tablist" aria-label="工具配置">
                    {!remote && (
                      <button
                        type="button"
                        role="tab"
                        aria-selected={toolTab === 'request'}
                        className={toolTab === 'request' ? 'active' : ''}
                        onClick={() => setToolTab('request')}
                      >
                        请求配置
                      </button>
                    )}
                    <button
                      type="button"
                      role="tab"
                      aria-selected={toolTab === 'input'}
                      className={toolTab === 'input' ? 'active' : ''}
                      onClick={() => setToolTab('input')}
                    >
                      输入参数
                    </button>
                    <button
                      type="button"
                      role="tab"
                      aria-selected={toolTab === 'output'}
                      className={toolTab === 'output' ? 'active' : ''}
                      onClick={() => setToolTab('output')}
                    >
                      输出结构
                    </button>
                  </div>

                  <div className="mcp-inspector-body">
                    {!remote && toolTab === 'request' && httpTool && (
                      <HttpRequest
                        onInvalid={(key, msg) =>
                          configurationIssue('http:' + selected + ':' + key, msg)
                        }
                        credentials={credentials}
                        tool={httpTool}
                        disabled={locked}
                        onChange={changeHttp}
                      />
                    )}

                    {toolTab === 'input' && (
                      <SchemaDefinition
                        schema={inputSchema}
                        onInvalid={(msg) => configurationIssue('input:' + selected, msg)}
                        readOnly={remote || locked}
                        onChange={(schema) =>
                          httpTool && changeHttp({ ...httpTool, inputSchema: schema })
                        }
                      />
                    )}

                    {toolTab === 'output' && (
                      <div className="mcp-output-panel">
                        {outputSchema ? (
                          <SchemaDefinition
                            schema={outputSchema}
                            onInvalid={(msg) => configurationIssue('output:' + selected, msg)}
                            readOnly={remote || locked}
                            onChange={(schema) =>
                              httpTool && changeHttp({ ...httpTool, outputSchema: schema })
                            }
                          />
                        ) : (
                          <div className="mcp-empty-inline">
                            <span>暂无输出结构</span>
                            {!remote && (
                              <Button
                                size="sm"
                                disabled={locked}
                                onClick={() =>
                                  httpTool &&
                                  changeHttp({ ...httpTool, outputSchema: objectSchema })
                                }
                              >
                                配置输出结构
                              </Button>
                            )}
                          </div>
                        )}
                        {remote && detail?.platformOutputSchemas?.[selected] && (
                          <details className="mcp-disclosure">
                            <summary>
                              <ChevronRight aria-hidden="true" />
                              <span>平台补充结构</span>
                            </summary>
                            <div className="mcp-disclosure-body">
                              <SchemaDefinition
                                schema={detail.platformOutputSchemas[selected]}
                                readOnly
                                onChange={() => undefined}
                              />
                            </div>
                          </details>
                        )}
                      </div>
                    )}
                  </div>
                </section>
              )}
            </div>
          </div>
        }
        right={
          <section className="mcp-pane mcp-debug-pane" aria-label="MCP 真实调试">
            <header className="mcp-pane-header">
              <div className="mcp-pane-title">
                <Terminal aria-hidden="true" />
                <h2>调试</h2>
              </div>
              {tool && (
                <div className="mcp-debug-controls">
                  <Select
                    className="mcp-debug-tool-select"
                    disabled={busy}
                    aria-label="当前调试工具"
                    value={selected}
                    onValueChange={handleSelectTool}
                  >
                    {tools.map((t) => (
                      <option key={t.name} value={t.name}>
                        {t.title || t.name}
                      </option>
                    ))}
                  </Select>
                  <Button
                    variant="default"
                    size="sm"
                    loading={busy && busyLabel === '调用工具'}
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
                  <strong>{remote ? '选择工具开始调试' : '新增或选择工具开始调试'}</strong>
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
                    key={selected}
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
                    disabled={busy || readOnly}
                  />

                  {generalFormErrors.map((v, i) => (
                    <ErrorMessage key={i} message={v} />
                  ))}
                </div>
              )}

              {error && errorArea === 'debug' && <ErrorMessage message={error} />}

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

              {(receipt || history.length > 0 || unknownTest || historyError) && (
                <section className="mcp-debug-result" aria-label="调试结果">
                  <div className="mcp-result-head">
                    <div className="mcp-result-status">
                      <span className="mcp-outcome-pill" data-tone={outcome.tone}>
                        {outcome.label}
                      </span>
                      {durationText && <span className="mcp-duration">{durationText}</span>}
                      {stale && <span className="mcp-stale-pill">旧配置</span>}
                      {receipt?.errorCode && receipt.state === 'failed' && (
                        <span className="mcp-empty-note">{serviceUnavailable}</span>
                      )}
                    </div>
                    {receipt?.state === 'completed' && !receipt.result?.isError && (
                      <div className="mcp-result-actions">
                        <Button
                          size="sm"
                          variant="outline"
                          disabled={busy || stale || !detail?.capabilities.saveExample || readOnly}
                          onClick={onExample}
                        >
                          保存为返回示例
                        </Button>
                        <Button
                          size="sm"
                          variant="outline"
                          disabled={
                            busy || stale || !detail?.capabilities.generateOutput || readOnly
                          }
                          onClick={onGenerate}
                        >
                          <Sparkles aria-hidden="true" />
                          生成出参结构
                        </Button>
                      </div>
                    )}
                  </div>

                  <div className="mcp-result-toolbar">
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

                  {resultTab === 'result' ? (
                    receipt?.result ? (
                      <pre className="mcp-json">{pretty(receipt.result)}</pre>
                    ) : (
                      <p className="mcp-empty-note">尚未收到结果</p>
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
                                  onClick={() => onReadOperation(item.operationId)}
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
                </section>
              )}
            </div>
          </section>
        }
      />

      <Dialog open={newTool} onOpenChange={setNewTool}>
        <DialogContent className="rw-modal mcp-dialog-sm">
          <DialogTitle>新增 HTTP 工具</DialogTitle>
          <DialogDescription>填写唯一的工具标识（字母开头）。</DialogDescription>
          <Input
            aria-label="新增工具标识"
            placeholder="例如 query_order"
            value={toolName}
            onChange={(e) => setToolName(e.target.value)}
          />
          <div className="rw-modal-actions">
            <Button onClick={() => setNewTool(false)}>取消</Button>
            <Button
              variant="default"
              disabled={
                !/^[A-Za-z][A-Za-z0-9_-]{0,79}$/.test(toolName) ||
                tools.some((t) => t.name === toolName)
              }
              onClick={() => {
                if (configuration.sourceType !== 'http') return;
                onChange({
                  ...configuration,
                  tools: [
                    ...configuration.tools,
                    {
                      name: toolName,
                      enabled: true,
                      inputSchema: objectSchema,
                      request: { method: 'GET', url: '' },
                      mappings: [],
                      response: { success: { statusCodes: [200], assertions: [] } },
                    },
                  ],
                });
                onSelect(toolName);
                setNewTool(false);
              }}
            >
              添加
            </Button>
          </div>
        </DialogContent>
      </Dialog>

      <Dialog
        open={!!candidate}
        onOpenChange={(open) => {
          if (!open) onCandidateClose();
        }}
      >
        <DialogContent className="rw-modal">
          <DialogTitle>确认出参结构</DialogTitle>
          <DialogDescription>
            {remote ? '确认后保存为平台补充结构。' : '确认后应用到当前草稿。'}
          </DialogDescription>
          {candidate?.warnings.map((warning, i) => (
            <p className="mcp-empty-note" key={i}>
              {warning}
            </p>
          ))}
          <div className="rw-diff">
            <div>
              <strong>已有定义</strong>
              <pre>{pretty(candidate?.existingSchema)}</pre>
            </div>
            <div>
              <strong>候选定义</strong>
              <SchemaDefinition
                schema={candidateSchema}
                onInvalid={setCandidateError}
                onChange={setCandidateSchema}
              />
            </div>
          </div>
          <div className="rw-modal-actions">
            <Button disabled={busy} onClick={onCandidateClose}>
              取消
            </Button>
            <Button
              variant="default"
              disabled={
                busy ||
                dirty ||
                !!candidateError ||
                !candidate?.applicable ||
                !detail?.capabilities.applyOutput
              }
              onClick={() => onCandidateApply(candidateSchema)}
            >
              确认并应用到草稿
            </Button>
          </div>
        </DialogContent>
      </Dialog>
    </section>
  );
}
