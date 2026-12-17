import {NameText} from '@/shared/ui/NameText';
import { useMemo, useRef, useState } from 'react';
import { Check, ChevronDown, Search } from 'lucide-react';
import { Button, Input, Popover, PopoverContent, PopoverTrigger } from '@/shared/ui';

export type ModelOption={id:string;name:string;model:string;provider:string;disabled?:boolean;reason?:string};

export function ModelPicker({ side, showSide=true, value, options, disabled, onChange }: { side:'A'|'B'; showSide?:boolean; value?:string; options:ModelOption[]; disabled?:boolean; onChange:(id:string)=>void }) {
  const [open,setOpen]=useState(false),[query,setQuery]=useState('');
  const optionRefs=useRef<(HTMLButtonElement|null)[]>([]);
  const selected=options.find(option=>option.id===value);
  const filtered=useMemo(()=>options.filter(option=>`${option.name} ${option.model} ${option.provider}`.toLowerCase().includes(query.trim().toLowerCase())),[options,query]);
  const groups=useMemo(()=>[...new Set(filtered.map(option=>option.provider))].map(provider=>({provider,options:filtered.filter(option=>option.provider===provider)})),[filtered]);
  const move=(direction:1|-1)=>{const enabled=optionRefs.current.filter((item):item is HTMLButtonElement=>Boolean(item&&!item.disabled));if(!enabled.length)return;const index=enabled.indexOf(document.activeElement as HTMLButtonElement);enabled[(index+direction+enabled.length)%enabled.length]?.focus();};
  const displayLabel = selected
    ? selected.name === selected.model
      ? selected.name
      : `${selected.name} · ${selected.model}`
    : '选择模型配置';
  return <div className={`model-picker ${showSide?'':'model-picker-full'}`}>{showSide&&<span className="side-tag">{side}</span>}<Popover open={open} onOpenChange={next=>{setOpen(next);if(!next)setQuery('');}}><PopoverTrigger asChild><Button className="model-picker-trigger" aria-label={showSide?`模型 ${side}`:'模型'} aria-haspopup="listbox" disabled={disabled}><span>{displayLabel}</span><ChevronDown/></Button></PopoverTrigger><PopoverContent className="model-picker-popover" align="start" onOpenAutoFocus={event=>{event.preventDefault();requestAnimationFrame(()=>document.querySelector<HTMLInputElement>(`[data-model-search="${side}"]`)?.focus());}}>
    <div className="model-search"><Search/><Input data-model-search={side} aria-label={`搜索模型 ${side}`} value={query} onChange={event=>setQuery(event.target.value)} onKeyDown={event=>{if(event.key==='ArrowDown'){event.preventDefault();move(1);}if(event.key==='ArrowUp'){event.preventDefault();move(-1);}}} placeholder="搜索模型名称或 ID"/></div>
    <div className="model-options" role="listbox" aria-label={`模型 ${side} 选项`} onKeyDown={event=>{if(event.key==='ArrowDown'){event.preventDefault();move(1);}if(event.key==='ArrowUp'){event.preventDefault();move(-1);}}}>{groups.map(group=><div className="model-group" key={group.provider}><div className="model-group-label">{group.provider}</div>{group.options.map(option=><button ref={node=>{optionRefs.current[filtered.indexOf(option)]=node;}} type="button" role="option" aria-selected={option.id===value} disabled={option.disabled} key={option.id} onClick={()=>{onChange(option.id);setOpen(false);}}><span><strong><NameText name={option.name}/></strong><small>{option.model}{option.reason?` · ${option.reason}`:''}</small></span>{option.id===value&&<Check/>}</button>)}</div>)}{!filtered.length&&<p className="model-no-results">没有匹配的模型</p>}</div>
  </PopoverContent></Popover></div>;
}
