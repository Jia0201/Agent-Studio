import type {
  Adapter,
  EndpointOperation,
  Operation,
} from '@agent-studio/contracts/legacy/index';
import { Field, Input, Select } from '@/shared/ui';
import { ADAPTERS, ADAPTER_PATHS } from '../types';

export function EndpointFields({
  operation,
  providerBase,
  providerProtocol,
  value,
  change,
}: {
  operation: Operation;
  providerBase: string;
  providerProtocol: Adapter;
  value?: EndpointOperation;
  change: (value: EndpointOperation) => void;
}) {
  const current: EndpointOperation = value ?? {
    adapter: providerProtocol,
    addressMode: 'inherit',
    timeoutMs: 120_000,
  };
  const update = (patch: Partial<EndpointOperation>) =>
    change({ ...current, ...patch });
  const base =
    current.addressMode === 'model-base'
      ? (current.baseUrlOverride ?? '')
      : providerBase.replace(/\/$/, '');
  const preview =
    current.addressMode === 'full-url'
      ? (current.requestUrl ?? '')
      : base + (ADAPTER_PATHS[current.adapter]?.[operation] ?? '');

  return (
    <div className="endpoint-fields">
      <Field label="协议适配器">
        <Select
          aria-label="协议适配器"
          value={current.adapter}
          onChange={(event) =>
            update({ adapter: event.target.value as Adapter })
          }
        >
          {ADAPTERS.map((adapter) => (
            <option key={adapter.id} value={adapter.id}>
              {adapter.name}
            </option>
          ))}
        </Select>
      </Field>
      <Field label="地址模式">
        <Select
          aria-label="地址模式"
          value={current.addressMode}
          onChange={(event) =>
            update({
              addressMode: event.target.value as EndpointOperation['addressMode'],
            })
          }
        >
          <option value="inherit">继承厂商默认地址</option>
          <option value="model-base">使用模型独立基础地址</option>
          <option value="full-url">使用完整请求 URL</option>
        </Select>
      </Field>
      {current.addressMode === 'model-base' && (
        <Field label="模型独立基础地址">
          <Input
            type="url"
            aria-label="模型独立基础地址"
            value={current.baseUrlOverride ?? ''}
            onChange={(event) =>
              update({ baseUrlOverride: event.target.value })
            }
          />
        </Field>
      )}
      {current.addressMode === 'full-url' && (
        <Field label="完整请求 URL">
          <Input
            type="url"
            aria-label="完整请求 URL"
            value={current.requestUrl ?? ''}
            onChange={(event) => update({ requestUrl: event.target.value })}
          />
        </Field>
      )}
      {['image', 'image-edit', 'video'].includes(operation) && (
        <>
          <Field label="异步任务查询地址">
            <Input
              aria-label="异步任务查询地址"
              placeholder="https://…/tasks/{taskId}"
              value={current.statusUrlTemplate ?? ''}
              onChange={(event) =>
                update({ statusUrlTemplate: event.target.value || undefined })
              }
            />
          </Field>
          <Field label="取消地址（可选）">
            <Input
              aria-label="取消地址"
              placeholder="https://…/tasks/{taskId}/cancel"
              value={current.cancelUrlTemplate ?? ''}
              onChange={(event) =>
                update({ cancelUrlTemplate: event.target.value || undefined })
              }
            />
          </Field>
        </>
      )}
      <Field label="请求超时（毫秒）">
        <Input
          type="number"
          min={1000}
          max={600_000}
          aria-label="请求超时"
          value={current.timeoutMs}
          onChange={(event) =>
            update({ timeoutMs: Number(event.target.value) })
          }
        />
      </Field>
      <div className="endpoint-preview">
        <span>最终请求地址预览</span>
        <code>{preview || '请完成接口地址配置'}</code>
      </div>
    </div>
  );
}
