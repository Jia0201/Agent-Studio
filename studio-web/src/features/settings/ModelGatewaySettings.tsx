import { ApiError, type Actor } from '@/shared/api/client';
import { Button, ErrorMessage, Input, RefreshButton, StudioQueryError } from '@/shared/ui';
import { useNavigationGuard } from '@/features/studio/useNavigationGuard';
import { fields, validField, type Gateway } from './modelGatewayPolicy';
import { useGatewaySettings } from './useModelGatewayPolicy';
import './model-gateway-settings.css';

function Usage({ data }: { data: Gateway['metrics'] }) {
  const { calls, failures, limited, tokens, reported, active, minuteCalls } = data;
  const values = [
    ['累计调用', calls.toLocaleString()], ['失败率', calls ? (100 * failures / calls).toFixed(2) + '%' : '—'],
    ['累计 Token', reported ? tokens.toLocaleString() : '—'], ['累计拦截', limited.toLocaleString()],
    ['当前并发', active], ['本分钟请求', minuteCalls.toLocaleString()],
  ];
  return <section aria-label="调用统计">
    <h3>调用统计</h3>
    <dl>{values.map(([name, value]) => <div key={name}><dt>{name}</dt><dd>{value}</dd></div>)}</dl>
    {calls === 0 ? <p>暂无已完成的下游请求。</p> :
      <p>共失败 {failures.toLocaleString()} 次。调用量包含模型发现、测试、轮询和下载，拦截单独计数。
        Token 取自厂商报告，{(calls - reported).toLocaleString()} 次请求未报告用量。</p>}
  </section>;
}

function saveError(error: unknown) {
  if (error instanceof ApiError && error.status === 409) return '策略已被更新，请核对最新值。';
  if (error instanceof ApiError && error.status === 400) return '请检查策略数值后再保存。';
  return '未能确认保存结果，请核对当前策略。';
}

export function ModelGatewaySettings(actor: Pick<Actor, 'userId' | 'workspaceId'>) {
  const { query, forbidden, save, locked, busy, dirty, needsRead, canSave, change, value, reset, submit, refresh } =
    useGatewaySettings(actor);
  const guard = useNavigationGuard(dirty && !forbidden);
  const data = query.data;
  return <section className="model-gateway-settings" aria-label="模型网关">
    {forbidden ? <ErrorMessage message="只有平台管理员可以查看模型网关。"/> :
      !data || !query.isFetchedAfterMount ? (query.error ?
        <StudioQueryError error="暂时无法读取模型网关策略。" retry={refresh} busy={busy}/> :
        <p role="status">正在读取模型网关策略…</p>) : <>
          <header>
            <h2>模型网关</h2>
          </header>
          {query.error && <ErrorMessage message="刷新失败，仍显示上次读取的策略。"/>}
          <p>所有工作空间和模型共用以下策略，保存后对新请求生效。</p>
          <form aria-label="下游调用策略" noValidate onSubmit={event => {
            event.preventDefault();
            submit();
          }}>
            <h3>下游调用策略</h3>
            <p>请求数或并发数达到任一上限时，网关会拒绝新请求。</p>
            <div className="model-gateway-fields">
              {fields.map(field => {
                const { key, label, min, max, hint } = field;
                const unsupported = data.policy[key] === undefined;
                const ok = unsupported || validField(value(key), field);
                return <div key={key}>
                  <label htmlFor={'gateway-' + key}>{label}</label>
                  <Input id={'gateway-' + key} inputMode="numeric" min={min} max={max} value={value(key)} disabled={locked || unsupported}
                    aria-invalid={!ok} aria-describedby={'gateway-help-' + key}
                    onChange={event => change(key, event.target.value)}/>
                  <small id={'gateway-help-' + key} role={ok ? undefined : 'alert'}>
                    {unsupported ? '升级模型网关后可设置' :
                      ok ? (value(key) === String(data.policy[key]) ? hint : '当前生效值为 ' + data.policy[key]) : '请输入 ' + min + ' 至 ' + max + ' 的整数'}
                  </small>
                </div>;
              })}
            </div>
            <footer>
              <Button type="submit" variant="default" disabled={!canSave}>
                {save.isPending ? '保存中…' : '保存策略'}
              </Button>
              {dirty && <Button type="button" disabled={locked} onClick={reset}>撤销修改</Button>}
              {(needsRead || query.isError) && <RefreshButton label="核对策略" busy={busy} onRefresh={refresh}/>}
              {save.isError ? <ErrorMessage message={saveError(save.error)}/> :
                save.isSuccess && !dirty && <span role="status">策略已保存</span>}
            </footer>
          </form>
          <Usage data={data.metrics}/>
        </>}
    {guard}
  </section>;
}
