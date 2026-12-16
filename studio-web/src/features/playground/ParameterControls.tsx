import { Button, Input, Select, Textarea } from '@/shared/ui';
import type { ParameterDefinition,ParameterKey,ParameterSetting,ParameterSettings } from '@agent-studio/contracts/legacy/index';
import { SliderField } from '@/shared/ui/SliderField';

const settingFor=(definition:ParameterDefinition,personal:ParameterSettings,session:ParameterSettings):ParameterSetting=>{
  const own=session[definition.key];if(own&&own.mode!=='inherit')return own;
  const saved=personal[definition.key];if(saved&&saved.mode!=='inherit')return saved;
  return definition.platformDefaultMode==='custom'?{mode:'custom',value:definition.platformDefaultValue!}:{mode:'provider-default'};
};

export function ParameterControls({showSave=true,definitions,personal,value,change,onSave,busy,onSystemTemplate,saveLabel='保存为我的默认参数',defaultMode='inherit'}:{showSave?:boolean;saveLabel?:string;onSystemTemplate?:()=>void;definitions:ParameterDefinition[];personal:ParameterSettings;value:ParameterSettings;change:(value:ParameterSettings)=>void;onSave:()=>void;busy?:boolean;defaultMode?:'inherit'|'custom'}){
  const supported=definitions.filter(item=>item.support==='supported');
  const set=(key:ParameterKey,next:ParameterSetting)=>change({...value,[key]:next});
  // 自定义编辑初态可以为空；只提交用户填写的值，不将范围下限或枚举首项当作默认值。
  const clear=(key:ParameterKey)=>{const next={...value};delete next[key];change(next);};
  const reset=(key:ParameterKey)=>set(key,{mode:'inherit'});
  const valueOf=(definition:ParameterDefinition)=>settingFor(definition,personal,value);
  const memberMode = defaultMode === 'custom';
  // Agent execution only inherits the settings available to the current member.
  const blockedReason = (definition: ParameterDefinition) => definition.disabledReason ??
    definition.disabledWhen?.find(condition => {
      const dependency = (memberMode ? supported : definitions).find(item => item.key === condition.key);
      if (!dependency) return false;
      const setting = valueOf(dependency);
      return setting.mode === 'custom' && setting.value === condition.equals;
    })?.reason;
  const edit=(definition:ParameterDefinition,raw:string|number)=>set(definition.key,{mode:'custom',value:raw});
  const field=(definition:ParameterDefinition)=>{
    const current=valueOf(definition),mode=value[definition.key]?.mode==='provider-default'?'inherit':value[definition.key]?.mode??defaultMode;
    const pendingCustom=defaultMode==='custom'&&!value[definition.key];
    const custom=mode==='custom',raw=!pendingCustom&&current.mode==='custom'?current.value:'',disabledReason=blockedReason(definition);
    if(definition.key==='system')return <div className="system-prompt-field" key={definition.key}><div className="parameter-heading"><span>系统提示词</span>{onSystemTemplate&&<Button variant="ghost" size="sm" onClick={onSystemTemplate}>选择提示词</Button>}</div><div className="parameter-mode-row"><Select aria-label="系统提示词来源" value={mode} onChange={event=>{const mode=event.target.value;if(mode==='custom')set('system',{mode:'custom',value:typeof raw==='string'?raw:''});else set('system',{mode:mode as 'inherit'|'provider-default'});}}><option value="inherit">默认</option><option value="custom">自定义</option></Select></div><Textarea aria-label="系统提示词" rows={3} disabled={!custom||Boolean(disabledReason)} value={typeof raw==='string'?raw:''} onChange={event=>edit(definition,event.target.value)} placeholder={custom?'输入系统提示词……':'当前未发送自定义系统提示词'}/></div>;
    if ((definition.key==='temperature'||definition.key==='top_p') && definition.min!=null && definition.max!=null && definition.step!=null) {const min=definition.min+(definition.exclusiveMin?definition.step:0),max=definition.max-(definition.exclusiveMax?definition.step:0);return <SliderField key={definition.key} label={definition.label} help={definition.description??definition.label} min={min} max={max} step={definition.step!} mode={mode} value={custom&&typeof raw==='number'?raw:undefined} fallback={typeof raw==='number'?raw:undefined} disabledReason={disabledReason} onMode={mode=>{if(mode==='custom'){if(defaultMode==='custom'&&typeof raw!=='number')clear(definition.key);else set(definition.key,{mode:'custom',value:typeof raw==='number'?raw:min});}else set(definition.key,{mode});}} onChange={next=>set(definition.key,{mode:'custom',value:next})} onReset={()=>reset(definition.key)} onClear={defaultMode==='custom'?()=>clear(definition.key):undefined}/>;}
    const input=<Input aria-label={definition.label} type={definition.type==='number'||definition.type==='integer'?'number':'text'} min={definition.min} max={definition.max} step={definition.step} disabled={!custom||Boolean(disabledReason)} value={String(raw)} onChange={event=>{if(defaultMode==='custom'&&event.target.value==='')clear(definition.key);else edit(definition,definition.type==='number'||definition.type==='integer'?Number(event.target.value):event.target.value);}}/>;
    const control=definition.options?<Select aria-label={definition.label} disabled={!custom||Boolean(disabledReason)} value={String(raw)} onChange={event=>edit(definition,event.target.value)}>{defaultMode==='custom'&&<option value="" disabled>选择值</option>}{definition.options.map(option=><option key={option} value={option}>{option}</option>)}</Select>:input;
    return <div className="parameter-compact" key={definition.key}><div className="parameter-heading"><span>{definition.label}</span><Select aria-label={`${definition.label}来源`} value={mode} onChange={event=>{const mode=event.target.value;if(mode==='custom'){if(defaultMode==='custom'){if(raw==='')clear(definition.key);else set(definition.key,{mode:'custom',value:raw});}else{const initial=definition.options?.[0]??definition.min??'';set(definition.key,{mode:'custom',value:initial});}}else set(definition.key,{mode:mode as 'inherit'|'provider-default'});}}><option value="inherit">默认</option><option value="custom">自定义</option></Select></div>{control}{disabledReason&&<p className="form-error">{disabledReason}</p>}</div>;
  };
  const primary=supported.filter(item=>!item.advanced),advanced=supported.filter(item=>item.advanced);
  const unavailable=definitions.filter(item=>item.support!=='supported');
  const showActions = supported.length > 0 && (showSave || !memberMode || Object.keys(value).length > 0);
  return (
    <div className="debug-parameters">
      {primary.map(field)}
      {advanced.length > 0 && (
        <details className="advanced-parameters">
          <summary>高级参数</summary>
          {advanced.map(field)}
        </details>
      )}
      {!supported.length && (
        <p className="hint">{memberMode ? '当前模型没有可在 Agent 中调整的参数。' : '当前模型在此操作下没有已核实、可调整的参数。'}</p>
      )}
      {unavailable.length > 0 && (
        <details className="advanced-parameters parameter-availability">
          <summary>未开放参数</summary>
          {unavailable.map(item => (
            <p className="hint" key={item.key}>
              {item.label} · {memberMode && item.disabledReason ? item.disabledReason : item.support === 'unsupported' ? '不支持' : '待核实'}
            </p>
          ))}
        </details>
      )}
      {showActions && (
        <div className="parameter-actions">
          <Button variant="ghost" onClick={() => change({})}>恢复默认</Button>
          {showSave && <Button variant="default" disabled={busy} onClick={onSave}>{busy ? '保存中…' : saveLabel}</Button>}
        </div>
      )}
    </div>
  );
}
