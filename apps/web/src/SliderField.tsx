import { Button, Slider } from '../../../packages/ui/index';
import { HelpTooltip } from './HelpTooltip';

export function SliderField({ label, help, min, max, step, value, fallback, onChange }: { label:string; help:string; min:number; max:number; step:number; value?:number; fallback?:number; onChange:(value:number|undefined)=>void }) {
  const effective=value??fallback??min;const explicit=value!==undefined;
  return <div className="slider-field"><div className="slider-label"><span>{label}</span><HelpTooltip label={label} content={help}/><span className={explicit?'slider-value':'slider-default'}>{explicit?value:'模型默认'}</span>{explicit&&<Button variant="ghost" size="sm" onClick={()=>onChange(undefined)}>恢复默认</Button>}</div><Slider aria-label={label} min={min} max={max} step={step} value={[effective]} onValueChange={values=>onChange(values[0])}/></div>;
}
