import { serviceUnavailable } from '@/shared/api/errorMessage';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { Star } from 'lucide-react';
import { ApiError, errorText, type Actor } from '@/shared/api/client';
import { chatModelErrors, chatModelLabel, modelDefaultQuery, selectedModel, setModelDefault } from '@/shared/api/modelDefault';
import { Button, ErrorMessage, RefreshButton, Select } from '@/shared/ui';
import './model-default.css';

export function useModelDefault(actor: Actor, notify: (message: string) => void) {
  const client = useQueryClient();
  const options = modelDefaultQuery(actor);
  const query = useQuery({ ...options, refetchOnWindowFocus: true });
  const ownQuery = { queryKey: options.queryKey, exact: true };
  const refreshBuilder = () => client.invalidateQueries({ queryKey: ['agent-builder'] });
  const refresh = () => Promise.all([client.invalidateQueries(ownQuery), refreshBuilder()]);
  const update = useMutation({
    mutationKey: options.queryKey,
    mutationFn: setModelDefault,
    retry: false,
    onSuccess: async (saved) => {
      await client.cancelQueries(ownQuery);
      client.setQueryData(options.queryKey, saved);
      void Promise.all([
        refreshBuilder(),
        client.invalidateQueries({ queryKey: ['deployments'] }),
      ]);
    },
    // Reconcile unavailable deployments and unknown write outcomes with a read, never a retry.
    onError: () => void refresh(),
  });
  const data = query.isSuccess ? query.data : undefined;
  const current = selectedModel(data);
  const disabled = query.isFetching || !data || update.isPending;
  const available = (id: string) => data?.models.some((model) => model.id === id);
  const choose = (id: string | null) => {
    if (disabled || (current?.id ?? null) === id || (id && !available(id))) return;
    update.mutate(id, {
      onSuccess: (result) => {
        const model = selectedModel(result);
        if (model) notify('已将「' + model.name + '」设为我的默认模型');
        else notify(id ? '该模型已不可用，请重新选择' : '已取消个人默认模型');
      },
    });
  };
  const errorMessage = query.isError
    ? preferenceError(query.error)
    : update.isError
      ? preferenceError(update.error)
      : '';
  return { query, update, data, current, available, choose, disabled, refresh, errorMessage };
}

export function preferenceError(error: unknown) {
  if (error instanceof ApiError) {
    const code = error.code ?? error.message;
    if (Object.hasOwn(chatModelErrors, code)) return chatModelErrors[code];
    if (error.code === 'MODEL_DEFAULT_UNAVAILABLE')
      return '该模型已不可用，请重新选择聊天模型，或检查模型配置。';
    if (error.code === 'MODEL_DEFAULT_SCHEMA_REQUIRED')
      return '当前环境尚未支持个人默认模型，请联系管理员完成数据库升级。';
    if (error.status === 503)
      return serviceUnavailable;
  }
  return errorText(error);
}

export function ModelDefaultControls({ preference }: { preference: ReturnType<typeof useModelDefault> }) {
  const { query, data, current, disabled, update, choose } = preference;
  return (
    <section className="model-default" aria-label="个人默认模型">
      <div className="model-default-info">
        <strong><Star aria-hidden="true" />我的默认模型</strong>
        <span className="hint">当前空间的首页创建助手新会话自动使用此模型。新建 Agent 时可在配置中单独调整。</span>
      </div>
      {query.isPending ? (
        <span className="hint" role="status">正在读取默认模型…</span>
      ) : query.isError ? (
        <div className="row-actions">
          <ErrorMessage message={preferenceError(query.error)} />
          <RefreshButton label="重试" busy={query.isFetching} onRefresh={() => query.refetch()} />
        </div>
      ) : data?.models.length ? (
        <div className="model-default-actions">
          <Select
            aria-label="我的默认模型"
            value={current?.id ?? ''}
            disabled={disabled}
            onValueChange={choose}
          >
            <option value="" disabled>未设置，选择可用的聊天模型</option>
            {data.models.map(({ id, name, model }) => (
              <option key={id} value={id}>{chatModelLabel(name, model)}</option>
            ))}
          </Select>
          {current && <Button disabled={disabled} onClick={() => choose(null)}>取消默认</Button>}
        </div>
      ) : (
        <span className="hint" role="status">暂无可用的聊天模型，请点击右上角「新增模型」快速添加。</span>
      )}
      {update.isPending && <span className="hint" role="status">正在保存…</span>}
      {update.isError && !query.isError && <ErrorMessage message={preferenceError(update.error)} />}
    </section>
  );
}
