import { Button, HelpTooltip, Input, Select, Slider, Textarea } from '@/shared/ui';
import type { ParameterDefinition,ParameterKey,ParameterSetting,ParameterSettings } from '@agent-studio/contracts/legacy/index';
import { SliderField } from '@/shared/ui/SliderField';
import './trial-parameters.css';

type PlaygroundProps = {
  definitions: ParameterDefinition[];
  value: ParameterSettings;
  change: (next: ParameterSettings) => void;
  onSystemTemplate?: () => void;
};

function optionLabel(key: ParameterKey, option: string) {
  if (key === 'thinking_mode') {
    if (option === 'enabled') return '开启';
    if (option === 'disabled') return '关闭';
  }
  return option;
}

// Published values are hints. Only explicit edits belong in a playground request.
export function PlaygroundParameters({ definitions, value, change, onSystemTemplate }: PlaygroundProps) {
  const fields = definitions.filter(item => item.support === 'supported' && item.key !== 'tools' && !item.disabledReason);
  const effective = (key: ParameterKey, settings: ParameterSettings) => {
    const setting = settings[key];
    return setting?.mode === 'custom' ? setting.value : definitions.find(item => item.key === key)?.providerDefaultValue;
  };
  const blocked = (item: ParameterDefinition, settings: ParameterSettings) =>
    item.disabledWhen?.find(rule => effective(rule.key, settings) === rule.equals);
  const thinking = effective('thinking_mode', value);
  const edit = (key: ParameterKey, raw: string | number) => {
    const next = { ...value };
    if (raw === '') delete next[key];
    else next[key] = { mode: 'custom', value: raw };
    const overrides: ParameterSettings = {};
    for (const item of fields) {
      const setting = next[item.key];
      if (setting?.mode === 'custom' && !blocked(item, next)) overrides[item.key] = setting;
    }
    change(overrides);
  };

  const field = (item: ParameterDefinition) => {
    const { key, label, options, step } = item;
    const conflict = blocked(item, value);
    const setting = value[key];
    const raw = !conflict && setting?.mode === 'custom' ? setting.value : '';
    const conditional = thinking === 'enabled' || thinking === 'disabled' ? item.providerDefaultsByThinkingMode?.[thinking] : undefined;
    const published = conditional ?? item.providerDefaultValue;
    const placeholder = String(published ?? '厂商默认');
    const numeric = item.type === 'number' || item.type === 'integer';
    const sliding = key === 'temperature' || key === 'top_p';
    const min = item.min != null && item.exclusiveMin && step ? item.min + step : item.min;
    const max = item.max != null && item.exclusiveMax && step ? item.max - step : item.max;
    const position = typeof raw === 'number' ? raw : published;
    const canSlide = sliding && typeof position === 'number' && min != null && max != null && step != null;
    return <div key={key} className="trial-parameter">
      <div className="parameter-heading">
        <span>{label}</span>
        {item.description && <HelpTooltip label={label} content={item.description}/>}
        {key === 'system' && onSystemTemplate && <Button variant="ghost" size="sm" disabled={!!conflict} onClick={onSystemTemplate}>选择提示词</Button>}
      </div>
      {key === 'system'
        ? <Textarea aria-label={label} rows={3} maxLength={item.maxLength} disabled={!!conflict}
            placeholder={placeholder} value={String(raw)} onChange={event => edit(key, event.target.value)}/>
        : options
          ? <Select aria-label={label} disabled={!!conflict} value={String(raw)} onValueChange={selected => edit(key, selected)}>
              <option value="">{published == null ? '厂商默认' : `厂商默认（${optionLabel(key, placeholder)}）`}</option>
              {options.map(option => <option key={option} value={option}>{optionLabel(key, option)}</option>)}
            </Select>
          : <Input aria-label={sliding ? `${label}数值` : label} type={numeric ? 'number' : 'text'} disabled={!!conflict}
              min={min} max={max} step={step} maxLength={item.maxLength} placeholder={placeholder} value={String(raw)}
              onChange={({ target }) => edit(key, numeric && target.value !== '' ? target.valueAsNumber : target.value)}/>}
      {canSlide && !conflict && <Slider aria-label={label} min={min} max={max} step={step} value={[position]}
        onValueChange={numbers => edit(key, numbers[0])}/>}
      {conflict && <p className="hint">{conflict.reason}</p>}
    </div>;
  };

  if (!fields.length) return <p className="hint">当前操作暂无可调参数</p>;
  return <div className="debug-parameters trial-parameters">
    {fields.map(field)}
    <div className="parameter-actions">
      <Button variant="ghost" size="sm" disabled={!Object.keys(value).length} onClick={() => change({})}>恢复默认</Button>
    </div>
  </div>;
}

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
    if(definition.key==='system')return <div className="system-prompt-field" key={definition.key}><div className="parameter-heading"><span>系统提示词</span>{onSystemTemplate&&<Button variant="ghost" size="sm" onClick={onSystemTemplate}>选择提示词</Button>}</div><div className="parameter-mode-row"><Select aria-label="系统提示词来源" value={mode} onChange={event=>{const mode=event.target.value;if(mode==='custom')set('system',{mode:'custom',value:typeof raw==='string'?raw:''});else set('system',{mode:mode as 'inherit'|'provider-default'});}}><option value="inherit">默认</option><option value="custom">自定义</option></Select></div><Textarea aria-label="系统提示词" rows={3} disabled={!custom||Boolean(disabledReason)} value={typeof raw==='string'?raw:''} onChange={event=>edit(definition,event.target.value)} placeholder={custom?'输入系统提示词……':memberMode?'当前未发送自定义系统提示词':undefined}/></div>;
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
        <p className="hint">{memberMode ? '当前模型没有可在 Agent 中调整的参数。' : '当前操作暂无可调参数'}</p>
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
