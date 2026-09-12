import { Button, Field, Input, Select, Textarea } from '../../../packages/ui/index';
import { parametersSchema, type Parameters } from '../../../packages/contracts/index';
import { parameterNames } from './api';
import { SliderField } from './SliderField';

const temperatureHelp='控制输出的随机性。数值越低，结果通常越稳定和确定；数值越高，表达通常越多样。不同厂商和模型的实际效果可能不同。';
const topPHelp='核采样参数。模型会从累计概率达到该值的候选 Token 中进行选择。数值越低，候选范围通常越集中。一般不建议同时大幅调整 Top P 和 Temperature。';
const choices:Partial<Record<keyof Parameters,string[]>>={size:['1024x1024','1536x1024','1024x1536','1280x720','720x1280'],quality:['auto','low','medium','high'],response_format:['mp3','wav','aac','flac','opus'],seconds:['4','8','12']};
const numeric:Partial<Record<keyof Parameters,{min:number;max:number;step?:number}>>={max_tokens:{min:1,max:131072},n:{min:1,max:4},speed:{min:.25,max:4,step:.25},dimensions:{min:1,max:65536},top_n:{min:1,max:100}};

export function ParameterControls({ supported, defaults, value, change, onSystemTemplate }: { onSystemTemplate?:()=>void; supported:(keyof Parameters)[]; defaults:Parameters; value:Parameters; change:(value:Parameters)=>void }) {
  const set=(key:keyof Parameters,next:unknown)=>{const draft={...value};if(next===undefined||next==='')delete draft[key];else Object.assign(draft,{[key]:next});change(parametersSchema.parse(draft));};
  return <div className="debug-parameters">
    {supported.includes('system')&&onSystemTemplate&&<Button variant="ghost" size="sm" onClick={onSystemTemplate}>选择提示词</Button>}
    {supported.includes('system')&&<Field label="系统提示词"><Textarea aria-label="系统提示词" rows={3} value={String(value.system??'')} onChange={event=>set('system',event.target.value||undefined)} placeholder="模型默认"/></Field>}
    {supported.includes('temperature')&&<SliderField label="Temperature" help={temperatureHelp} min={0} max={2} step={.1} value={value.temperature} fallback={defaults.temperature} onChange={next=>set('temperature',next)}/>}
    {supported.includes('top_p')&&<SliderField label="Top P" help={topPHelp} min={0} max={1} step={.05} value={value.top_p} fallback={defaults.top_p} onChange={next=>set('top_p',next)}/>}
    {supported.filter(key=>!['system','temperature','top_p','tools'].includes(key)).map(key=><div className={key==='max_tokens'?'compact-parameter':''} key={key}><Field label={parameterNames[key]}>{choices[key]?<Select aria-label={parameterNames[key]} value={String(value[key]??'')} onChange={event=>set(key,event.target.value||undefined)}><option value="">模型默认</option>{choices[key]!.map(option=><option key={option}>{option}</option>)}</Select>:<Input aria-label={parameterNames[key]} type={numeric[key]?'number':'text'} {...numeric[key]} value={String(value[key]??'')} onChange={event=>set(key,event.target.value?numeric[key]?Number(event.target.value):event.target.value:undefined)} placeholder="模型默认"/>}</Field></div>)}
    {supported.includes('tools')&&<details><summary>函数定义 · JSON</summary><p className="hint">仅发送定义，不在 Studio 内执行函数。</p><Textarea aria-label="函数定义 JSON" rows={4} defaultValue={value.tools?JSON.stringify(value.tools,null,2):''} onBlur={event=>{try{set('tools',event.target.value?JSON.parse(event.target.value):undefined);event.target.setCustomValidity('');}catch{event.target.setCustomValidity('函数定义必须为有效 JSON 数组');event.target.reportValidity();}}}/></details>}{!supported.length&&<p className="hint">当前配置未声明可覆盖参数。</p>}
  </div>;
}
