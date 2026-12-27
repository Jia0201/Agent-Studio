import { Check, Minus } from 'lucide-react';
import { RefreshButton, StudioQueryError } from '@/shared/ui';
import { isForbidden } from './settingsApi';
import { features, names, useRuntimeOverview, type RuntimeRow } from './useRuntimeOverview';
import './runtime-settings.css';

function Capabilities({rows}: {rows: RuntimeRow[]}) {
  const activeRows = features.filter(([id]) => rows.some(item => item.capabilities.includes(id)));
  return <div className="runtime-matrix">
    <table aria-label="底座能力对比">
      <thead><tr>
        <th scope="col">底座能力</th>
        {rows.map(item => <th key={item.id} scope="col">
          <strong>{names[item.id]}</strong><small>v{item.version}</small>
          {!item.enabled ? <span className="studio-status">未启用</span> :
            item.available ? <span className="studio-status studio-status--succeeded">可用</span> :
              <span className="studio-status studio-status--unknown">不可用</span>}
        </th>)}
      </tr></thead>
      <tbody>
        {activeRows.map(([id, label]) => <tr key={id}>
          <th scope="row">{label}</th>
          {rows.map(item => <td key={item.id}>
            {item.capabilities.includes(id)
              ? <Check aria-label="支持" role="img"/>
              : <Minus aria-label="未声明支持" role="img"/>}
          </td>)}
        </tr>)}
        {!activeRows.length && <tr><td colSpan={rows.length + 1}>暂无能力信息</td></tr>}
      </tbody>
    </table>
  </div>;
}

function policyError(error: unknown) {
  return isForbidden(error) ? '无查看权限' : '读取失败';
}

export function RuntimeSettings({platformAdmin, workspaceId}: {platformAdmin: boolean; workspaceId?: string}) {
  const {catalog, compaction, sandbox, busy, refresh, data} = useRuntimeOverview(platformAdmin, workspaceId);
  const rows = data?.rows ?? [];
  const policy = sandbox.isSuccess ? sandbox.data : undefined;
  const scripts = policy?.scriptsEnabled && policy.gatewayScripts && policy.policies.length > 0;
  const denied = isForbidden(catalog.error);
  const policyFailures = [compaction, sandbox].filter(item => item.isError && !isForbidden(item.error));
  const mode = data?.mode;
  const session = mode === 'required' ? '独立容器' : mode === 'execution' ? '网关运行'
    : mode === 'off' ? '原生服务' : '未获取';

  return <section className="runtime-settings" aria-label="执行底座">
    <header>
      <h2>执行底座</h2>
      {data && <span role="status">共 {rows.length} 个 · {rows.filter(r => r.enabled && r.available).length} 个可用</span>}
    </header>
    {catalog.isError ? <StudioQueryError retry={refresh} busy={busy}
      error={denied ? '没有查看执行底座的权限。' : '无法读取执行底座，请重新加载。'}/> :
      !data ? <p role="status">正在读取执行底座…</p> :
        rows.length ? <Capabilities rows={rows}/> : <p role="status">暂未接入执行底座</p>}
    {!catalog.isError && (platformAdmin || mode) && <section className="runtime-policies" aria-label="运行策略">
      <h3>运行策略</h3>
      <dl>
        {data && <div><dt>普通会话</dt><dd>{session}</dd></div>}
        {platformAdmin && <>
          <div><dt>对话压缩</dt><dd>{compaction.isError ? policyError(compaction.error) :
            compaction.isPending ? '读取中…' : !compaction.data ? '已关闭'
            : mode === 'execution' ? '已开启' : mode ? '当前模式不适用' : '开关已开启'}</dd></div>
          <div><dt>脚本沙箱</dt><dd>{sandbox.isError ? policyError(sandbox.error) :
            !policy ? '读取中…' : !policy.scriptsEnabled ? '已关闭' : !policy.policies.length ? '未配置'
            : !policy.effectiveMode || policy.gatewayScripts === null ? '状态未确认'
            : scripts ? '已开启' : '未启用'}</dd></div>
          {scripts && policy?.effectiveMode && policy.policies.map((rule, index) =>
            <div key={index}><dt>{rule.name}</dt><dd>禁止联网 · 超时 {rule.timeoutSeconds} 秒 · 输出上限 {rule.maxOutputBytes % 1024 === 0
              ? rule.maxOutputBytes / 1024 + ' KiB' : rule.maxOutputBytes + ' 字节'}</dd></div>)}
        </>}
      </dl>
      {platformAdmin && policyFailures.length > 0 && (
        <RefreshButton label="重新加载" busy={busy} onRefresh={() => Promise.all(policyFailures.map(item => item.refetch()))}/>
      )}
    </section>}
  </section>;
}
