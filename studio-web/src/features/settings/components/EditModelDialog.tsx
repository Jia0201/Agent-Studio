import { useEffect, useRef, useState, type FormEvent } from 'react';
import { Check, X } from 'lucide-react';
import {
  operationLabels,
  type DeploymentInput,
  type Operation,
  type Parameters,
  type Protocol,
} from '@agent-studio/contracts/legacy/index';
import {
  ParameterFields,
  RECOMMENDED_PARAMETER_DEFAULTS,
  withRecommendedDefaults,
} from '@/features/playground/components/ParameterFields';
import {
  errorText,
  parameterKeys,
  parameterNames,
  put,
  supportedOperations,
  type Actor,
  type Deployment,
} from '@/shared/api/client';
import {
  Button,
  Dialog,
  DialogContent,
  DialogTitle,
  ErrorMessage,
  Field,
  Input,
  Select,
} from '@/shared/ui';
import { ADAPTERS, PROTOCOLS } from '../types';
import { EndpointFields } from './EndpointFields';

function deriveBaseUrl(deployment: Deployment): string {
  if (deployment.baseUrl) return deployment.baseUrl;
  const chat = deployment.config.endpointConfig?.chat;
  if (chat?.addressMode === 'model-base' && chat.baseUrlOverride) {
    return chat.baseUrlOverride;
  }
  if (chat?.addressMode === 'full-url' && chat.requestUrl) {
    for (const suffix of [
      '/chat/completions',
      '/responses',
      '/messages',
      '/images/generations',
      '/images/edits',
    ]) {
      if (chat.requestUrl.endsWith(suffix)) {
        return chat.requestUrl.slice(0, -suffix.length);
      }
    }
    return chat.requestUrl;
  }
  return (
    PROTOCOLS.find((item) => item.id === (deployment.protocol ?? 'openai'))
      ?.url ?? ''
  );
}

export function EditModelDialog({
  deployment,
  open,
  onOpenChange,
  actor,
  onSaved,
}: {
  deployment?: Deployment;
  open: boolean;
  onOpenChange: (open: boolean) => void;
  actor: Actor;
  onSaved: (message: string) => Promise<void>;
}) {
  const [name, setName] = useState('');
  const [modelId, setModelId] = useState('');
  const [contextWindow, setContextWindow] = useState('');
  const [protocol, setProtocol] = useState('openai');
  const [baseUrl, setBaseUrl] = useState('');
  const [initialBaseUrl, setInitialBaseUrl] = useState('');
  const [initialProtocol, setInitialProtocol] = useState('openai');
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
  const [endpointEdited, setEndpointEdited] = useState(false);
  const [endpointOperation, setEndpointOperation] = useState<Operation>('chat');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const requestLock = useRef(false);

  useEffect(() => {
    if (!open || !deployment) return;
    const resolvedProtocol = deployment.protocol ?? 'openai';
    const resolvedBaseUrl = deriveBaseUrl(deployment);
    setName(deployment.name);
    setModelId(deployment.config.model);
    setContextWindow(deployment.config.contextWindow?.toString() ?? '');
    setProtocol(resolvedProtocol);
    setInitialProtocol(resolvedProtocol);
    setBaseUrl(resolvedBaseUrl);
    setInitialBaseUrl(resolvedBaseUrl);
    setApiKey('');
    const ops = deployment.config.capabilities.operations.length
      ? deployment.config.capabilities.operations
      : (['chat'] as Operation[]);
    setOperations(ops);
    setEndpointOperation(ops[0]);
    setVision(deployment.config.capabilities.vision ?? false);
    setCancel(deployment.config.capabilities.cancel ?? false);
    const initialSupported = deployment.config.capabilities.parameters ?? [];
    setSupportedParams(initialSupported);
    setParameters(
      withRecommendedDefaults(
        initialSupported,
        deployment.config.parameters ?? {}
      )
    );
    setEndpointConfig(deployment.config.endpointConfig ?? {});
    setEndpointEdited(false);
    setError('');
  }, [open, deployment]);

  if (!deployment) return null;

  // The provider may be shared by several models with different native routes.
  const editableProtocol = PROTOCOLS.find((item) => item.id === protocol)?.id;
  const possibleOperations = editableProtocol
    ? supportedOperations[editableProtocol]
    : operations;
  const protocolLabel = protocol === 'native'
    ? '厂商原生协议'
    : ADAPTERS.find((adapter) => adapter.id === protocol)?.name ?? protocol;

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

  const submit = async (event: FormEvent) => {
    event.preventDefault();
    if (requestLock.current) return;
    requestLock.current = true;
    setBusy(true);
    setError('');
    try {
      const trimmedBaseUrl = baseUrl.trim();
      const baseChanged =
        trimmedBaseUrl !== initialBaseUrl || protocol !== initialProtocol;
      const payload: Record<string, unknown> = {
        name: name.trim(),
        model: modelId.trim(),
        contextWindow: operations.includes('chat') && contextWindow ? Number(contextWindow) : null,
        capabilities: {
          operations,
          vision,
          parameters: supportedParams,
          cancel,
        },
        parameters,
      };
      if (editableProtocol && baseChanged) {
        payload.protocol = editableProtocol;
        payload.baseUrl = trimmedBaseUrl;
      }
      if (editableProtocol && endpointEdited) {
        payload.endpointConfig = endpointConfig;
      }
      if (apiKey.trim()) {
        payload.apiKey = apiKey.trim();
      }
      await put(`/deployments/${deployment.id}`, payload);
      await onSaved(`模型「${name.trim()}」已更新`);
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
      <DialogContent presentation="sheet" className="edit-model-dialog" aria-describedby={undefined}>
        <header className="model-dialog-header">
          <div className="model-dialog-header-left">
            <DialogTitle>编辑模型</DialogTitle>
          </div>
          <Button
            size="icon"
            variant="ghost"
            aria-label="关闭编辑模型"
            disabled={busy}
            onClick={() => onOpenChange(false)}
          >
            <X />
          </Button>
        </header>

        <form
          id="edit-model-form"
          className="model-dialog-body"
          onSubmit={(event) => void submit(event)}
        >
          <fieldset className="stack interaction-fieldset" disabled={busy}>
            <div className="model-form-grid">
              <Field label="模型名称">
                <Input
                  aria-label="模型名称"
                  required
                  maxLength={80}
                  value={name}
                  onChange={(event) => setName(event.target.value)}
                />
              </Field>
              <Field label="模型 ID">
                <Input
                  aria-label="模型 ID"
                  required
                  maxLength={160}
                  value={modelId}
                  onChange={(event) => {
                    setModelId(event.target.value);
                    setContextWindow('');
                  }}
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
                  disabled={!editableProtocol}
                  onChange={(event) => {
                    const next = event.target.value as Protocol;
                    setProtocol(next);
                    setContextWindow('');
                    const allowed = supportedOperations[next];
                    const filtered = operations.filter((op) =>
                      allowed.includes(op)
                    );
                    const nextOps = filtered.length
                      ? filtered
                      : allowed.slice(0, 1);
                    setOperations(nextOps);
                    setEndpointOperation(nextOps[0]);
                  }}
                >
                  {!editableProtocol && (
                    <option value={protocol}>{protocolLabel || '厂商预置协议'}</option>
                  )}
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
                  readOnly={!editableProtocol}
                  required={!!editableProtocol}
                  placeholder="由厂商线路提供"
                  maxLength={500}
                  value={baseUrl}
                  onChange={(event) => {
                    setBaseUrl(event.target.value);
                    setContextWindow('');
                  }}
                />
              </Field>

              <div className="model-form-full">
                <Field
                  label="更新 API Key（选填）"
                  hint="当前密钥已加密保存；留空表示保持原密钥不变，填写则更新当前模型的密钥。"
                >
                  <Input
                    aria-label="更新 API Key"
                    type="password"
                    autoComplete="new-password"
                    minLength={4}
                    maxLength={8192}
                    placeholder="留空则保持当前密钥不变"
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
                          disabled={!editableProtocol}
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
                {editableProtocol ? (
                  <fieldset className="endpoint-config">
                    <legend>接口路径与超时覆盖</legend>
                    {operations.length > 1 && (
                      <Field label="配置操作">
                        <Select
                          aria-label="接口配置操作"
                          value={endpointOperation}
                          onChange={(event) =>
                            setEndpointOperation(event.target.value as Operation)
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
                      providerProtocol={editableProtocol}
                      value={endpointConfig[endpointOperation]}
                      change={(value) => {
                        const previous = endpointConfig.chat;
                        if (endpointOperation === 'chat' && (value.adapter !== (previous?.adapter ?? editableProtocol) ||
                            value.addressMode !== (previous?.addressMode ?? 'inherit') ||
                            value.requestUrl !== previous?.requestUrl || value.baseUrlOverride !== previous?.baseUrlOverride)) {
                          setContextWindow('');
                        }
                        setEndpointEdited(true);
                        setEndpointConfig((prev) => ({
                          ...prev,
                          [endpointOperation]: value,
                        }));
                      }}
                    />
                  </fieldset>
                ) : (
                  <p className="hint">接口协议、地址和模型能力沿用厂商预置线路。</p>
                )}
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

            <p className="hint">
              编辑后自动保存新版本，历史对话和已发布的智能体快照不受影响。
            </p>
            <ErrorMessage message={error} />
          </fieldset>
        </form>

        <footer className="model-dialog-footer">
          <Button disabled={busy} onClick={() => onOpenChange(false)}>
            取消
          </Button>
          <Button
            type="submit"
            form="edit-model-form"
            variant="default"
            loading={busy}
            loadingLabel="保存中…"
            disabled={busy || !name.trim() || !modelId.trim() || (!!editableProtocol && !baseUrl.trim())}
          >
            保存修改
          </Button>
        </footer>
      </DialogContent>
    </Dialog>
  );
}
