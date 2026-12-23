import { useEffect,useState,type ReactNode } from 'react';
import { Copy, Download, X } from 'lucide-react';
import { Button, ErrorMessage } from '@/shared/ui';
import { statusLabels, type Operation,type ParameterSettings,type Parameters, type RunView, type Usage } from '@agent-studio/contracts/legacy/index';
import { api,downloadJson,errorText, formatDate, formatUsage, pretty,type Deployment,type ParameterSettingsView } from '@/shared/api/client';
import { PlaygroundParameters } from './ParameterControls';
import { RunAttemptPicker } from './RunAttemptPicker';
import { HelpTooltip } from '@/shared/ui/HelpTooltip';
const tabHelp:Record<string,string>={'参数':'未调整的参数沿用厂商默认值。修改仅在当前调试中生效，不影响历史运行。','请求':'页面只展示脱敏后的请求，API Key、授权头和其他敏感字段不会显示。','用量':'缓存与推理 Token 不重复累计，不估算费用。'};

type Side='A'|'B';type Attempt=NonNullable<RunView['attempts']>[number];
function UsageDetails({usage}: {usage: Usage | null | undefined}) {
  if (usage == null) return <p className="hint">暂无用量数据</p>;
  const rows = [
    ['输入 Token', usage.inputTokens], ['输出 Token', usage.outputTokens],
    ['总 Token', usage.totalTokens], ['缓存输入（子集）', usage.cacheTokens],
    ['推理 Token（子集）', usage.reasoningTokens], ['图片张数', usage.images],
    ['音频秒', usage.audioSeconds], ['视频秒', usage.videoSeconds],
  ].filter(([, value]) => value != null);
  return <>
    {rows.length > 0 && <dl className="kv">{rows.map(([label, value]) =>
      <div key={label}><dt>{label}</dt><dd>{formatUsage(value)}</dd></div>
    )}</dl>}
    <p className="hint">总量来源：{usage.totalSource === 'reported' ? '厂商报告' : usage.totalSource === 'derived' ? '由输入与输出推导' : '未提供'}</p>
    {usage.raw != null && <><h3>原始 usage</h3><pre className="json-output">{pretty(usage.raw)}</pre></>}
    <p className="hint">映射：{usage.source} · v{usage.schemaVersion}</p>
  </>;
}

export function DebugPanel({open,side,dual=false,modelNames,tab,operation,deployment,parameterSettings,selectedRun,selectedAttempt,candidates,onClose,onSide,onTab,onParameters,onParameterSettings,onRun,onAttempt,notify,onSystemTemplate}:{onSystemTemplate?:()=>void;open:boolean;side:Side;dual?:boolean;modelNames?:Record<Side,string>;tab:string;operation:Operation;deployment?:Deployment;parameterSettings:ParameterSettings;selectedRun?:RunView;selectedAttempt?:Attempt;candidates:RunView[];onClose:()=>void;onSide:(side:Side)=>void;onTab:(tab:string)=>void;onParameters:(value:Parameters)=>void;onParameterSettings:(value:ParameterSettings)=>void;onRun:(id:string)=>void;onAttempt:(id:string)=>void;notify:(message:string)=>void}){
  const [definitions,setDefinitions]=useState<ParameterSettingsView['definitions']>();
  const [settingsError,setSettingsError]=useState('');
  useEffect(() => {
    setDefinitions(undefined);
    setSettingsError('');
    if (!open || !deployment) return;
    const controller = new AbortController();
    void api<ParameterSettingsView>(
      `/deployments/${encodeURIComponent(deployment.id)}/parameter-settings?operation=${operation}&parameterBase=provider-default`,
      { signal: controller.signal },
    ).then(view => {
      if (!controller.signal.aborted) setDefinitions(view.definitions);
    }).catch(error => {
      if (!controller.signal.aborted) setSettingsError(errorText(error));
    });
    return () => controller.abort();
  }, [open, deployment?.id, operation]);
  const changeSettings=(next:ParameterSettings)=>{onParameterSettings(next);const custom=Object.fromEntries(Object.entries(next).flatMap(([key,setting])=>setting?.mode==='custom'?[[key,setting.value]]:[]));onParameters(custom as Parameters);};
  const history=!selectedRun&&!candidates.length?null:<div className="debug-history"><div className="debug-divider"/>{selectedRun&&<div className="history-status"><span className="history-badge">历史快照</span><HelpTooltip label="历史快照" content="修改参数不会影响本次运行。"/></div>}<RunAttemptPicker label="历史运行" value={selectedRun?.id??''} options={[{value:'',label:'下一次运行'},...candidates.map(run=>({value:run.id,label:`${formatDate(run.createdAt)} · ${run.snapshot.model}`,detail:`Run ${run.id.slice(0,8)} · ${statusLabels[run.status]}`}))]} onChange={onRun}/>{!!selectedRun?.attempts?.length&&<RunAttemptPicker label="运行尝试" value={selectedAttempt?.id??''} options={(selectedRun.attempts??[]).map((attempt,index)=>({value:attempt.id,label:`Attempt ${index+1}`,detail:statusLabels[attempt.status]}))} onChange={onAttempt}/>}</div>;
  let content:ReactNode;
  if(tab==='参数')content=<>
    <ErrorMessage message={settingsError}/>
    {definitions
      ? <PlaygroundParameters definitions={definitions} value={parameterSettings} change={changeSettings} onSystemTemplate={onSystemTemplate}/>
      : !settingsError && <p className="hint">{deployment ? '正在加载参数定义…' : '请先选择模型'}</p>}
    {history}
    {selectedRun&&<details className="historical-parameters"><summary>本次运行的冻结参数</summary><pre className="json-output">{pretty({parameters:selectedRun.snapshot.parameters,omittedParameters:selectedRun.snapshot.omittedParameters,parameterDefinitionVersion:selectedRun.snapshot.parameterDefinitionVersion})}</pre></details>}
  </>;
  else if(tab==='请求')content=<>{selectedAttempt?.request != null ? <>
    <pre className="json-output">{pretty(selectedAttempt.request)}</pre>
    <Button className="full" onClick={()=>void navigator.clipboard.writeText(pretty(selectedAttempt.request)).then(()=>notify('已复制脱敏请求')).catch(()=>notify('浏览器未允许复制'))}><Copy/>复制脱敏请求</Button>
  </> : <p className="hint">{!selectedRun && candidates.length ? '请选择历史运行' : '暂无请求记录'}</p>}{history}</>;
  else if(tab==='响应'){
    const response=selectedAttempt??selectedRun;
    content=<>{selectedRun && response ? <>
      <p className="hint">{statusLabels[response.status]} · Run {selectedRun.id.slice(0,8)}</p>
      {(response.text || response.result != null) && <pre className="json-output">{response.text||pretty(response.result)}</pre>}
      <ErrorMessage message={response.error}/>
      <Button onClick={()=>downloadJson(`运行-${selectedRun.id}.json`,selectedRun)}><Download/>导出运行记录</Button>
    </> : <p className="hint">{candidates.length ? '请选择历史运行' : '暂无响应记录'}</p>}{history}</>;
  }
  else content=<><UsageDetails usage={selectedRun && (selectedAttempt ? selectedAttempt.usage : selectedRun.usage)}/>{history}</>;
  return <aside id="debug-panel" className="debug-panel" aria-label="调试" aria-hidden={!open} inert={!open}>
    <div className="debug-inner">
      <div className="debug-head"><h2>调试</h2><span className="spacer"/><Button variant="ghost" size="icon" aria-label="关闭调试" onClick={onClose}><X/></Button></div>
      <div className="debug-body">
        {dual && <div className="segment full" role="group" aria-label="切换调试模型">
          {(['A','B'] as Side[]).map(value => {
            const name = modelNames?.[value] || `模型 ${value}`;
            return <button key={value} type="button" className={side === value ? 'active' : ''}
              style={{ minWidth: 0 }} aria-pressed={side === value} onClick={() => onSide(value)} title={name}>
              <span className="name-text">{name}</span>
            </button>;
          })}
        </div>}
        <div className="tabs" role="tablist" aria-label="调试内容">{['参数','请求','响应','用量'].map(value=><div className="debug-tab" key={value}><button role="tab" aria-selected={value===tab} className={value===tab?'active':''} onClick={()=>onTab(value)}>{value}</button>{tabHelp[value]&&<HelpTooltip label={value} content={tabHelp[value]}/>}</div>)}</div>
        {content}
      </div>
    </div>
  </aside>;
}
