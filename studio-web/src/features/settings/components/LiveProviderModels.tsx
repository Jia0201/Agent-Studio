import { useEffect, useRef, useState, type FormEvent } from 'react';
import { Plus, RefreshCw, Search } from 'lucide-react';
import { operationLabels, type Operation } from '@agent-studio/contracts/legacy/index';
import { api, ApiError, post } from '@/shared/api/client';
import { clientUuid } from '@/shared/lib/uuid';
import { Button, ErrorMessage, Field, Input, Select } from '@/shared/ui';
import type { CatalogProvider } from '../types';
import { searchModels, type LiveModel } from '../modelSearch';

type Identity = { profileId: string; apiKey: string; workspaceId?: string };
type Lookup = { identity: Identity; delay: number };
const limit = 100;
const messages: Record<string, string> = {
  MODEL_DIRECTORY_AUTH_FAILED: '厂商鉴权失败，请检查 API Key 和模型列表读取权限。',
  MODEL_DIRECTORY_RATE_LIMITED: '获取模型的请求过于频繁，请稍后重试。',
  MODEL_DIRECTORY_UNAVAILABLE: '暂时无法连接厂商，请稍后重试。',
  MODEL_DIRECTORY_INVALID: '厂商返回的模型列表无法识别，请稍后重试。',
  MODEL_DIRECTORY_UNSUPPORTED: '当前厂商或线路不支持获取模型列表，可通过自定义添加模型。',
  INVALID_CATALOG_MODEL: '所选模型已不可用，请刷新模型列表后重新选择。',
};

function failure(cause: unknown, fallback: string) {
  return (cause instanceof ApiError && cause.code && messages[cause.code]) || fallback;
}

function validate(fields: { profileId: string; apiKey: string; workspaceId: string }):
  { identity?: Identity; error?: string } {
  const { profileId } = fields;
  const apiKey = fields.apiKey.trim();
  const workspaceId = fields.workspaceId.trim();
  if (profileId === 'business-cn') {
    if (!workspaceId) return {};
    if (!/^[a-zA-Z0-9_-]{1,100}$/.test(workspaceId)) {
      return { error: '业务空间 ID 只能包含字母、数字、下划线和短横线。' };
    }
  }
  if (!apiKey) return {};
  if (!/^[!-~]{4,8192}$/.test(apiKey)) {
    return { error: '请填写完整的 API Key，密钥中不能包含空格或中文字符。' };
  }
  return { identity: profileId === 'business-cn' ? { profileId, apiKey, workspaceId } : { profileId, apiKey } };
}

export function LiveProviderModels({
  provider, busy, setBusy, onBack, onCancel, onSaved,
}: {
  provider: CatalogProvider;
  busy: boolean;
  setBusy: (value: boolean) => void;
  onBack: () => void;
  onCancel: () => void;
  onSaved: (message: string) => Promise<void>;
}) {
  const path = `/provider-catalog/${encodeURIComponent(provider.id)}`;
  const blank = { profileId: provider.connectionProfiles?.[0]?.id ?? 'default', apiKey: '', workspaceId: '' };
  const [fields, setFields] = useState(blank);
  const [lookup, setLookup] = useState<Lookup>();
  const [loading, setLoading] = useState(false);
  const [models, setModels] = useState<LiveModel[]>();
  const [choices, setChoices] = useState(new Map<string, string>());
  const [selected, setSelected] = useState<string[]>([]);
  const [search, setSearch] = useState('');
  const [error, setError] = useState('');
  const submitLock = useRef(false);
  const idempotencyKey = useRef('');

  function edit(next: typeof fields, delay = 450) {
    const { identity, error } = validate(next);
    setFields(next);
    setModels(undefined);
    setChoices(new Map());
    setSelected([]);
    setSearch('');
    setError(error ?? '');
    setLoading(!!identity);
    setLookup(identity ? { identity, delay } : undefined);
  }

  useEffect(() => {
    if (!lookup) return;
    const controller = new AbortController();
    const { signal } = controller;
    const fetchModels = async () => {
      if (signal.aborted) return;
      try {
        const result = await api<{ models: LiveModel[] }>(`${path}/models`, {
          method: 'POST',
          body: JSON.stringify(lookup.identity),
          signal,
        });
        if (signal.aborted) return;
        if (!Array.isArray(result.models) ||
            result.models.some((model) => typeof model?.id !== 'string' || !Array.isArray(model.operations))) {
          setError(messages.MODEL_DIRECTORY_INVALID);
          return;
        }
        setModels(result.models);
      } catch (cause) {
        if (!signal.aborted) setError(failure(cause, '获取模型列表失败，请检查网络后重试。'));
      } finally {
        if (!signal.aborted) setLoading(false);
      }
    };
    const timer = window.setTimeout(fetchModels, lookup.delay);
    return () => {
      window.clearTimeout(timer);
      controller.abort();
    };
  }, [lookup, path]);

  const checked = new Set(selected);
  const needsRoute = models?.some(({ id, operations }) => checked.has(id) && !operations.length && !choices.has(id));
  const canSave = !busy && !!lookup && !needsRoute && !!models && selected.length > 0 && selected.length <= limit;

  async function submit(event: FormEvent) {
    event.preventDefault();
    if (!canSave || !lookup || submitLock.current) return;
    submitLock.current = true;
    setBusy(true);
    setError('');
    try {
      const manual = [...choices].filter(([id]) => checked.has(id));
      const result = await post<{ deploymentIds: string[] }>(`${path}/import`, {
        source: 'live', ...lookup.identity, modelIds: selected, idempotencyKey: idempotencyKey.current,
        ...(manual.length ? { routeChoices: Object.fromEntries(manual) } : {}),
      });
      edit(blank);
      await onSaved(`已添加 ${result.deploymentIds.length} 个 ${provider.name} 模型`);
      onCancel();
    } catch (cause) {
      setError(failure(cause, '添加模型未完成，请先检查已添加的模型再重试。'));
    } finally {
      submitLock.current = false;
      setBusy(false);
    }
  }

  function select(ids: string[]) {
    if (ids.length > limit) return;
    idempotencyKey.current = clientUuid();
    setSelected(ids);
  }

  const query = search.trim().toLowerCase();
  const visible = searchModels(models ?? [], query);
  const routes = provider.routes.filter(route => route.runtimeStatus === 'implemented-unverified');
  const eligible = visible.filter(({ id, operations }) => operations.length || choices.has(id)).map(({ id }) => id);
  const all = eligible.length > 0 && eligible.every((id) => checked.has(id));
  const combined = new Set([...selected, ...eligible]);

  return (
    <>
      <form id="preset-model-form" className="model-dialog-body preset-model-form" onSubmit={submit}>
        <fieldset className="preset-config-stack interaction-fieldset" disabled={busy}>
          {provider.connectionProfiles && provider.connectionProfiles.length > 1 && (
            <div className="model-form-grid preset-model-fields">
              <Field label="接入线路">
                <Select aria-label="接入线路" value={fields.profileId}
                  onValueChange={(profileId) => edit({ ...fields, profileId, workspaceId: '' })}>
                  {provider.connectionProfiles.map(({ id, name }) => (
                    <option key={id} value={id}>{name}</option>
                  ))}
                </Select>
              </Field>
              {fields.profileId === 'business-cn' && (
                <Field label="业务空间 ID">
                  <Input aria-label="业务空间 ID" required maxLength={100}
                    placeholder="填写对应云服务业务空间 ID" value={fields.workspaceId}
                    onChange={(event) => edit({ ...fields, workspaceId: event.target.value })} />
                </Field>
              )}
            </div>
          )}
          <div className="model-form-grid preset-model-fields">
            <Field label="API Key">
              <Input aria-label="API Key" type="password" autoComplete="new-password"
                required minLength={4} maxLength={8192} placeholder="粘贴你的 API Key"
                value={fields.apiKey} onChange={(event) => edit({ ...fields, apiKey: event.target.value })} />
            </Field>
            <Field label="搜索模型">
              <span className="search-field">
                <Search aria-hidden="true" />
                <Input aria-label="搜索模型 ID" type="search" disabled={!models?.length}
                  placeholder={models?.length ? `搜索 ${models.length} 个模型的 ID 或能力` : '按模型 ID 或能力搜索'}
                  value={search} onChange={(event) => setSearch(event.target.value)}
                  onKeyDown={(event) => {
                    if (event.key === 'Enter') event.preventDefault();
                  }} />
              </span>
            </Field>
          </div>

          {loading && <p role="status" className="hint">正在获取 {provider.name} 的最新模型…</p>}
          <ErrorMessage message={error} />
          {models && (
            <div className={models.length > 6 ? 'preset-model-picker preset-model-picker--long' : 'preset-model-picker'}>
              <div className="preset-model-picker-header">
                <span>已选 {selected.length} 个模型，最多 {limit} 个</span>
                <div className="preset-model-picker-actions">
                  {eligible.length > 0 && combined.size <= limit && (
                    <button type="button" onClick={() => select(all
                      ? selected.filter((id) => !eligible.includes(id))
                      : [...combined])}>
                      {all ? '取消全选' : '全选'}{query ? '搜索结果' : ''}
                    </button>
                  )}
                  <button type="button" onClick={() => edit(fields, 0)}>
                    <RefreshCw size={14} aria-hidden="true" />刷新模型
                  </button>
                </div>
              </div>
              {visible.length ? (
                <div className="preset-model-list" role="group" aria-label="可选模型">
                  {visible.map(({ id, operations }) => (
                    <div key={id} className="preset-model-row">
                      <label className="preset-model-option">
                      <input type="checkbox" aria-label={id} checked={checked.has(id)}
                        disabled={!checked.has(id) && selected.length >= limit}
                        onChange={(event) => select(event.target.checked ? [...selected, id]
                          : selected.filter((item) => item !== id))} />
                      <span className="preset-model-row-info"><strong>{id}</strong></span>
                      {!!operations.length && <span className="preset-model-row-ops">
                        {operations.map((op) => (
                          <span key={op}>{operationLabels[op]}</span>
                        ))}
                      </span>}
                      </label>
                      {!operations.length && (
                        <Select aria-label={`${id} 接入能力`} value={choices.get(id) ?? ''}
                          disabled={!checked.has(id) && selected.length >= limit}
                          onValueChange={route => {
                            const next = new Map(choices);
                            if (route) next.set(id, route);
                            else next.delete(id);
                            setChoices(next);
                            select(route ? [...new Set([...selected, id])] : selected.filter(item => item !== id));
                          }}>
                          <option value="">选择能力</option>
                          {routes.map(route => (
                            <option key={route.id} value={route.id}>
                              {route.operations.map(op => operationLabels[op as Operation]).join('、')}
                              {routes.some(other => other.id !== route.id && other.operations[0] === route.operations[0])
                                ? ` · ${route.id}` : ''}
                            </option>
                          ))}
                        </Select>
                      )}
                    </div>
                  ))}
                </div>
              ) : (
                <p role="status" className="hint">{models.length ? '没有匹配的模型' : '厂商未返回可用模型'}</p>
              )}
            </div>
          )}
          {error && !loading && !models && lookup && (
            <div><Button size="sm" onClick={() => edit(fields, 0)}>重试</Button></div>
          )}
        </fieldset>
      </form>
      <footer className="model-dialog-footer">
        <Button disabled={busy} onClick={onBack}>返回选择</Button>
        <span className="spacer" />
        <Button disabled={busy} onClick={onCancel}>取消</Button>
        <Button type="submit" form="preset-model-form" variant="default"
          loading={busy} loadingLabel="添加中…" disabled={!canSave}>
          {needsRoute ? '请选择接入能力' : <><Plus />添加 {selected.length} 个模型</>}
        </Button>
      </footer>
    </>
  );
}
