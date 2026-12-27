import { useEffect, useMemo, useRef, useState, type FormEvent } from 'react';
import {
  ArrowLeft,
  Check,
  Search,
  SlidersHorizontal,
  Sparkles,
  X,
} from 'lucide-react';
import {
  operationLabels,
  type Adapter,
  type DeploymentInput,
  type Operation,
  type Parameters,
  type Protocol,
} from '@agent-studio/contracts/legacy/index';
import {
  ParameterFields,
  RECOMMENDED_PARAMETER_DEFAULTS,
} from '@/features/playground/components/ParameterFields';
import {
  errorText,
  parameterKeys,
  parameterNames,
  post,
  supportedOperations,
  type Actor,
} from '@/shared/api/client';
import {
  Button,
  Dialog,
  DialogContent,
  DialogTitle,
  Empty,
  ErrorMessage,
  Field,
  Input,
  Select,
} from '@/shared/ui';
import {
  PROTOCOLS,
  catalogOperations,
  type Catalog,
  type CatalogProvider,
} from '../types';
import { EndpointFields } from './EndpointFields';
import { LiveProviderModels } from './LiveProviderModels';
import { modelFilters } from '../useModelDirectory';

type AddMode = 'preset' | 'custom';

export function AddModelDialog({
  open,
  onOpenChange,
  catalog,
  catalogError,
  actor,
  onSaved,
}: {
  open: boolean;
  onOpenChange: (open: boolean) => void;
  catalog?: Catalog;
  catalogError: string;
  actor: Actor;
  onSaved: (message: string) => Promise<void>;
}) {
  const [mode, setMode] = useState<AddMode>('preset');
  const [search, setSearch] = useState('');
  const [capability, setCapability] = useState('');
  const [selectedPreset, setSelectedPreset] = useState<CatalogProvider>();

  // Custom model form state
  const [name, setName] = useState('');
  const [modelId, setModelId] = useState('');
  const [contextWindow, setContextWindow] = useState('');
  const [protocol, setProtocol] = useState<Protocol>('openai');
  const [baseUrl, setBaseUrl] = useState(PROTOCOLS[0].url);
  const [apiKey, setApiKey] = useState('');
  const [operations, setOperations] = useState<Operation[]>(['chat']);
  const [vision, setVision] = useState(false);
  const [cancel, setCancel] = useState(false);
  const [supportedParams, setSupportedParams] = useState<(keyof Parameters)[]>(
    []
  );
  const [parameters, setParameters] = useState<Parameters>({});
  const [endpointConfig, setEndpointConfig] = useState<
    DeploymentInput['endpointConfig']
  >({});
  const [endpointOperation, setEndpointOperation] = useState<Operation>('chat');

  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const requestLock = useRef(false);

  useEffect(() => {
    if (open) return;
    setMode('preset');
    setSearch('');
    setCapability('');
    setSelectedPreset(undefined);
    setName('');
    setModelId('');
    setContextWindow('');
    setProtocol('openai');
    setBaseUrl(PROTOCOLS[0].url);
    setApiKey('');
    setOperations(['chat']);
    setVision(false);
    setCancel(false);
    setSupportedParams([]);
    setParameters({});
    setEndpointConfig({});
    setEndpointOperation('chat');
    setError('');
  }, [open]);

  const presetCards = useMemo(() => {
    const q = search.trim().toLowerCase();
    return catalog?.providers.filter((provider) =>
      [provider.name, provider.id, ...catalogOperations(provider)].some(value => value.toLowerCase().includes(q)) &&
      (!capability || catalogOperations(provider).some(op => op === capability || (op === 'asr' && capability === 'tts')))
    ) ?? [];
  }, [catalog, search, capability]);

  const possibleOperations = supportedOperations[protocol];

  const toggleOperation = (op: Operation) => {
    setOperations((prev) => {
      if (prev.includes(op)) {
        if (prev.length === 1) return prev;
        const next = prev.filter((item) => item !== op);
        if (endpointOperation === op) setEndpointOperation(next[0]);
        return next;
      }
      return [...prev, op];
    });
  };

  const submitCustom = async (event: FormEvent) => {
    event.preventDefault();
    if (requestLock.current) return;
    if (operations.length === 0) {
      setError('请至少选择一种模型能力');
      return;
    }
    requestLock.current = true;
    setBusy(true);
    setError('');
    try {
      await post('/deployments', {
        name: name.trim(),
        model: modelId.trim(),
        ...(operations.includes('chat') && contextWindow && { contextWindow: Number(contextWindow) }),
        protocol,
        baseUrl: baseUrl.trim(),
        apiKey: apiKey.trim(),
        capabilities: {
          operations,
          vision,
          parameters: supportedParams,
          cancel,
        },
        parameters,
        endpointConfig,
      });
      await onSaved(`模型「${name.trim()}」已添加`);
      onOpenChange(false);
    } catch (cause) {
      setError(errorText(cause));
    } finally {
      requestLock.current = false;
      setBusy(false);
    }
  };

  return (
    <Dialog open={open} onOpenChange={(next) => !busy && onOpenChange(next)}>
      <DialogContent
        presentation="sheet"
        className="add-model-dialog"
        aria-describedby={undefined}
      >
        <header className="model-dialog-header">
          <div className="model-dialog-header-left">
            {selectedPreset && mode === 'preset' ? (
              <>
                <Button
                  size="icon"
                  variant="ghost"
                  aria-label="返回模型列表"
                  disabled={busy}
                  onClick={() => {
                    setSelectedPreset(undefined);
                    setError('');
                  }}
                >
                  <ArrowLeft />
                </Button>
                <DialogTitle>新增模型 · {selectedPreset.name}</DialogTitle>
              </>
            ) : (
              <>
                <DialogTitle>新增模型</DialogTitle>
                <div className="model-mode-switch" role="tablist" aria-label="新增模型方式">
                  <button
                    type="button"
                    role="tab"
                    aria-selected={mode === 'preset'}
                    className={mode === 'preset' ? 'active' : ''}
                    disabled={busy}
                    onClick={() => {
                      setMode('preset');
                      setError('');
                    }}
                  >
                    快速添加
                  </button>
                  <button
                    type="button"
                    role="tab"
                    aria-selected={mode === 'custom'}
                    className={mode === 'custom' ? 'active' : ''}
                    disabled={busy}
                    onClick={() => {
                      setMode('custom');
                      setSelectedPreset(undefined);
                      setError('');
                    }}
                  >
                    自定义模型
                  </button>
                </div>
              </>
            )}
          </div>
          <Button
            size="icon"
            variant="ghost"
            aria-label="关闭新增模型"
            disabled={busy}
            onClick={() => onOpenChange(false)}
          >
            <X />
          </Button>
        </header>

        {mode === 'preset' && !selectedPreset && (
          <div className="model-dialog-body">
            <div className="preset-toolbar">
              <div className="search-field">
                <Search />
                <Input
                  aria-label="搜索厂商"
                  placeholder="搜索厂商，如 DeepSeek、Qwen、Claude…"
                  value={search}
                  onChange={(event) => setSearch(event.target.value)}
                />
              </div>
              <Select
                aria-label="能力筛选"
                value={capability}
                onChange={(event) => setCapability(event.target.value)}
              >
                <option value="">全部能力</option>
                {modelFilters.filter(({ id }) => id && catalog?.providers.some(provider =>
                  catalogOperations(provider).some(op => op === id || (op === 'asr' && id === 'tts'))
                )).map(({ id, label }) => <option key={id} value={id}>{label}</option>)}
              </Select>
            </div>
            <ErrorMessage message={catalogError} />
            {!catalog && !catalogError ? (
              <p className="hint" role="status">
                正在加载厂商列表…
              </p>
            ) : (
              <div className="preset-grid">
                {!search.trim() && !capability && (
                  <button
                    type="button"
                    className="preset-card preset-card--custom"
                    onClick={() => {
                      setMode('custom');
                      setError('');
                    }}
                  >
                    <div className="preset-card-top">
                      <span className="preset-card-title">
                        <SlidersHorizontal size={16} />
                        <strong>自定义兼容模型</strong>
                      </span>
                      <span className="preset-region">自定义</span>
                    </div>
                    <p className="preset-card-desc">
                      填入模型 ID、接口地址与 API Key，支持 OpenAI / Anthropic /
                      Gemini 兼容及中转服务。
                    </p>
                    <div className="preset-card-caps">
                      <span>OpenAI 兼容</span>
                      <span>Anthropic</span>
                      <span>Gemini</span>
                    </div>
                  </button>
                )}
                {presetCards.map((provider) => {
                  const ops = catalogOperations(provider);
                  return (
                    <button
                      type="button"
                      key={provider.id}
                      className="preset-card"
                      onClick={() => setSelectedPreset(provider)}
                    >
                      <div className="preset-card-top">
                        <span className="preset-card-title">
                          <Sparkles size={15} />
                          <strong>{provider.name}</strong>
                        </span>
                        <span className="preset-region">
                          {provider.region === 'cn' ? '国内' : '全球'}
                        </span>
                      </div>
                      <p className="preset-card-desc">
                        填写 API Key 后自动获取最新模型
                      </p>
                      <div className="preset-card-caps">
                        {ops.length > 0 ? (
                          ops.map((op) => (
                            <span key={op}>
                              {operationLabels[op as Operation] ?? op}
                            </span>
                          ))
                        ) : (
                          <span>待适配</span>
                        )}
                      </div>
                    </button>
                  );
                })}
              </div>
            )}
            {catalog && presetCards.length === 0 && (
              <Empty title="没有找到匹配的厂商">
                <Button
                  variant="default"
                  onClick={() => {
                    setMode('custom');
                    setError('');
                  }}
                >
                  改为自定义添加
                </Button>
              </Empty>
            )}
          </div>
        )}

        {open && mode === 'preset' && selectedPreset && (
          <LiveProviderModels
            key={`${actor.userId}:${actor.workspaceId}:${selectedPreset.id}`}
            provider={selectedPreset}
            busy={busy}
            setBusy={setBusy}
            onBack={() => setSelectedPreset(undefined)}
            onCancel={() => onOpenChange(false)}
            onSaved={onSaved}
          />
        )}

        {mode === 'custom' && (
          <form
            id="custom-model-form"
            className="model-dialog-body"
            onSubmit={(event) => void submitCustom(event)}
          >
            <fieldset className="stack interaction-fieldset" disabled={busy}>
              <div className="model-form-grid">
                <Field label="模型名称">
                  <Input
                    aria-label="模型名称"
                    required
                    maxLength={80}
                    placeholder="如：我的主力模型"
                    value={name}
                    onChange={(event) => setName(event.target.value)}
                  />
                </Field>
                <Field label="模型 ID">
                  <Input
                    aria-label="模型 ID"
                    required
                    maxLength={160}
                    placeholder="如：gpt-4.1-mini / deepseek-chat"
                    value={modelId}
                    onChange={(event) => setModelId(event.target.value)}
                  />
                </Field>
                {operations.includes('chat') && (
                  <Field label="上下文窗口（Token）">
                    <Input
                      aria-label="上下文窗口（Token）"
                      type="number"
                      min={1}
                      max={2147483647}
                      step={1}
                      placeholder="可选，按实际部署容量填写"
                      value={contextWindow}
                      onChange={(event) => setContextWindow(event.target.value)}
                    />
                  </Field>
                )}
                <Field label="接口协议">
                  <Select
                    aria-label="接口协议"
                    value={protocol}
                    onChange={(event) => {
                      const next = event.target.value as Protocol;
                      const prevDefault = PROTOCOLS.find(
                        (item) => item.id === protocol
                      )?.url;
                      const nextDefault = PROTOCOLS.find(
                        (item) => item.id === next
                      )?.url;
                      setProtocol(next);
                      if (nextDefault && (!baseUrl || baseUrl === prevDefault)) {
                        setBaseUrl(nextDefault);
                      }
                      const nextOps = supportedOperations[next].slice(0, 1);
                      setOperations(nextOps);
                      setEndpointOperation(nextOps[0]);
                    }}
                  >
                    {PROTOCOLS.filter(
                      (item) => item.id !== 'mock' || actor.mockEnabled
                    ).map((item) => (
                      <option key={item.id} value={item.id}>
                        {item.name}
                      </option>
                    ))}
                  </Select>
                </Field>
                <Field label="接口地址 (Base URL)">
                  <Input
                    aria-label="接口地址"
                    type="url"
                    required
                    maxLength={500}
                    placeholder="https://api.openai.com/v1"
                    value={baseUrl}
                    onChange={(event) => setBaseUrl(event.target.value)}
                  />
                </Field>
                <div className="model-form-full">
                  <Field
                    label="API Key"
                    hint="数据库加密存储，保存后不回显明文。"
                  >
                    <Input
                      aria-label="API Key"
                      type="password"
                      autoComplete="new-password"
                      required
                      minLength={4}
                      maxLength={8192}
                      placeholder="输入该模型的 API Key"
                      value={apiKey}
                      onChange={(event) => setApiKey(event.target.value)}
                    />
                  </Field>
                </div>
                <div className="model-form-full">
                  <Field label="支持的能力">
                    <div className="capability-toggle-group">
                      {possibleOperations.map((op) => {
                        const active = operations.includes(op);
                        return (
                          <button
                            type="button"
                            key={op}
                            aria-pressed={active}
                            className={`capability-toggle ${active ? 'active' : ''}`}
                            onClick={() => toggleOperation(op)}
                          >
                            {active && <Check />}
                            {operationLabels[op]}
                          </button>
                        );
                      })}
                    </div>
                  </Field>
                </div>
              </div>

              <details className="model-advanced-details">
                <summary>高级设置（视觉、超时、自定义路径与默认参数）</summary>
                <div className="model-advanced-content">
                  <div className="checkbox-grid">
                    <label>
                      <input
                        type="checkbox"
                        checked={vision}
                        onChange={(event) => setVision(event.target.checked)}
                      />
                      支持视觉输入
                    </label>
                    <label>
                      <input
                        type="checkbox"
                        checked={cancel}
                        onChange={(event) => setCancel(event.target.checked)}
                      />
                      声明取消支持
                    </label>
                  </div>
                  <fieldset className="endpoint-config">
                    <legend>接口路径与超时覆盖</legend>
                    {operations.length > 1 && (
                      <Field label="配置操作">
                        <Select
                          aria-label="接口配置操作"
                          value={endpointOperation}
                          onChange={(event) =>
                            setEndpointOperation(
                              event.target.value as Operation
                            )
                          }
                        >
                          {operations.map((op) => (
                            <option key={op} value={op}>
                              {operationLabels[op]}
                            </option>
                          ))}
                        </Select>
                      </Field>
                    )}
                    <EndpointFields
                      operation={endpointOperation}
                      providerBase={baseUrl}
                      providerProtocol={protocol as Adapter}
                      value={endpointConfig[endpointOperation]}
                      change={(value) =>
                        setEndpointConfig((prev) => ({
                          ...prev,
                          [endpointOperation]: value,
                        }))
                      }
                    />
                  </fieldset>
                  <fieldset>
                    <legend>允许调整的参数</legend>
                    <div className="checkbox-grid">
                      {parameterKeys.map((key) => (
                        <label key={key}>
                          <input
                            type="checkbox"
                            checked={supportedParams.includes(key)}
                            onChange={(event) => {
                              setSupportedParams((prev) =>
                                event.target.checked
                                  ? [...prev, key]
                                  : prev.filter((item) => item !== key)
                              );
                              if (event.target.checked) {
                                const recommended =
                                  RECOMMENDED_PARAMETER_DEFAULTS[key];
                                if (recommended !== undefined) {
                                  setParameters((prev) =>
                                    prev[key] === undefined
                                      ? { ...prev, [key]: recommended }
                                      : prev
                                  );
                                }
                              } else {
                                setParameters((prev) => {
                                  const next = { ...prev };
                                  delete next[key];
                                  return next;
                                });
                              }
                            }}
                          />
                          {parameterNames[key]}
                        </label>
                      ))}
                    </div>
                  </fieldset>
                  {supportedParams.length > 0 && (
                    <ParameterFields
                      supported={supportedParams}
                      value={parameters}
                      change={setParameters}
                    />
                  )}
                </div>
              </details>
              <ErrorMessage message={error} />
            </fieldset>
          </form>
        )}

        {mode === 'custom' && (
          <footer className="model-dialog-footer">
            <Button disabled={busy} onClick={() => onOpenChange(false)}>
              取消
            </Button>
            <Button
              type="submit"
              form="custom-model-form"
              variant="default"
              loading={busy}
              loadingLabel="保存中…"
              disabled={
                busy ||
                !name.trim() ||
                !modelId.trim() ||
                !baseUrl.trim() ||
                !apiKey.trim()
              }
            >
              保存模型
            </Button>
          </footer>
        )}
      </DialogContent>
    </Dialog>
  );
}
