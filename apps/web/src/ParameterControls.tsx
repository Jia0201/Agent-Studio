import { Button, Input, Select, Textarea } from '../../../packages/ui/index';
import type { ParameterDefinition,ParameterKey,ParameterSetting,ParameterSettings } from '../../../packages/contracts/index';
import { SliderField } from './SliderField';

const settingFor=(definition:ParameterDefinition,personal:ParameterSettings,session:ParameterSettings):ParameterSetting=>{
  const own=session[definition.key];if(own&&own.mode!=='inherit')return own;
  const saved=personal[definition.key];if(saved&&saved.mode!=='inherit')return saved;
  return definition.platformDefaultMode==='custom'?{mode:'custom',value:definition.platformDefaultValue!}:{mode:'provider-default'};
};

export function ParameterControls({definitions,personal,value,change,onSave,busy,onSystemTemplate}:{onSystemTemplate?:()=>void;definitions:ParameterDefinition[];personal:ParameterSettings;value:ParameterSettings;change:(value:ParameterSettings)=>void;onSave:()=>void;busy?:boolean}){
  const supported=definitions.filter(item=>item.support==='supported');
  const set=(key:ParameterKey,next:ParameterSetting)=>change({...value,[key]:next});
  const reset=(key:ParameterKey)=>set(key,{mode:'inherit'});
  const valueOf=(definition:ParameterDefinition)=>settingFor(definition,personal,value);
  const edit=(definition:ParameterDefinition,raw:string|number)=>set(definition.key,{mode:'custom',value:raw});
  const field=(definition:ParameterDefinition)=>{
    const current=valueOf(definition),custom=current.mode==='custom',raw=custom?current.value:'';
    if(definition.key==='system')return <div className="system-prompt-field" key={definition.key}><div className="parameter-heading"><span>系统提示词</span>{onSystemTemplate&&<Button variant="ghost" size="sm" onClick={onSystemTemplate}>选择提示词</Button>}</div><div className="parameter-mode-row"><Select aria-label="系统提示词来源" value={value[definition.key]?.mode??'inherit'} onChange={event=>{const mode=event.target.value;if(mode==='custom')set('system',{mode:'custom',value:typeof raw==='string'?raw:''});else set('system',{mode:mode as 'inherit'|'provider-default'});}}><option value="inherit">继承</option><option value="provider-default">不发送</option><option value="custom">自定义</option></Select></div><Textarea aria-label="系统提示词" rows={3} disabled={!custom||Boolean(definition.disabledReason)} value={typeof raw==='string'?raw:''} onChange={event=>edit(definition,event.target.value)} placeholder={custom?'输入系统提示词……':'当前未发送自定义系统提示词'}/></div>;
    if(definition.key==='temperature'||definition.key==='top_p')return <SliderField key={definition.key} label={definition.label} help={definition.description??definition.label} min={definition.min!} max={definition.max!} step={definition.step!} mode={value[definition.key]?.mode??'inherit'} value={custom&&typeof raw==='number'?raw:undefined} fallback={typeof raw==='number'?raw:undefined} disabledReason={definition.disabledReason} onMode={mode=>{if(mode==='custom')set(definition.key,{mode:'custom',value:typeof raw==='number'?raw:definition.min!});else set(definition.key,{mode});}} onChange={next=>set(definition.key,{mode:'custom',value:next})} onReset={()=>reset(definition.key)}/>;
    const input=<Input aria-label={definition.label} type={definition.type==='number'||definition.type==='integer'?'number':'text'} min={definition.min} max={definition.max} step={definition.step} disabled={!custom||Boolean(definition.disabledReason)} value={String(raw)} onChange={event=>edit(definition,definition.type==='number'||definition.type==='integer'?Number(event.target.value):event.target.value)}/>;
    const control=definition.options?<Select aria-label={definition.label} disabled={!custom||Boolean(definition.disabledReason)} value={String(raw)} onChange={event=>edit(definition,event.target.value)}>{definition.options.map(option=><option key={option} value={option}>{option}</option>)}</Select>:input;
    return <div className="parameter-compact" key={definition.key}><div className="parameter-heading"><span>{definition.label}</span><Select aria-label={`${definition.label}来源`} value={value[definition.key]?.mode??'inherit'} onChange={event=>{const mode=event.target.value;if(mode==='custom')set(definition.key,{mode:'custom',value:typeof raw==='number'?raw:definition.min??0});else set(definition.key,{mode:mode as 'inherit'|'provider-default'});}}><option value="inherit">继承</option><option value="provider-default">厂商默认</option><option value="custom">自定义</option></Select></div>{control}{definition.disabledReason&&<p className="form-error">{definition.disabledReason}</p>}</div>;
  };
  const primary=supported.filter(item=>!item.advanced),advanced=supported.filter(item=>item.advanced);
  return <div className="debug-parameters">{primary.map(field)}{advanced.length>0&&<details className="advanced-parameters"><summary>高级参数</summary>{advanced.map(field)}</details>}{!supported.length&&<p className="hint">当前模型在此操作下没有已核实、可调整的参数。</p>}{supported.length>0&&<div className="parameter-actions"><Button variant="ghost" onClick={()=>change({})}>恢复默认</Button><Button variant="default" disabled={busy} onClick={onSave}>{busy?'保存中…':'保存为我的默认参数'}</Button></div>}</div>;
}
