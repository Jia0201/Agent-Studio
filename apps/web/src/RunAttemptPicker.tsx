import { useRef, useState } from 'react';
import { Check, ChevronDown } from 'lucide-react';
import { Button, Popover, PopoverContent, PopoverTrigger } from '../../../packages/ui/index';

export type PickerOption={value:string;label:string;detail?:string};

export function RunAttemptPicker({ label, value, options, onChange }: { label:string; value:string; options:PickerOption[]; onChange:(value:string)=>void }) {
  const [open,setOpen]=useState(false);const refs=useRef<(HTMLButtonElement|null)[]>([]);const selected=options.find(option=>option.value===value)??options[0];
  const move=(direction:1|-1)=>{const buttons=refs.current.filter((node):node is HTMLButtonElement=>Boolean(node));const index=buttons.indexOf(document.activeElement as HTMLButtonElement);buttons[(index+direction+buttons.length)%buttons.length]?.focus();};
  return <div className="run-picker"><span>{label}</span><Popover open={open} onOpenChange={setOpen}><PopoverTrigger asChild><Button className="run-picker-trigger" aria-label={label} aria-haspopup="listbox"><span>{selected?.label}</span><ChevronDown/></Button></PopoverTrigger><PopoverContent className="run-picker-popover" align="start" onOpenAutoFocus={event=>{event.preventDefault();requestAnimationFrame(()=>refs.current[0]?.focus());}}><div role="listbox" aria-label={`${label}选项`} onKeyDown={event=>{if(event.key==='ArrowDown'){event.preventDefault();move(1);}if(event.key==='ArrowUp'){event.preventDefault();move(-1);}}}>{options.map((option,index)=><button key={option.value||'next'} ref={node=>{refs.current[index]=node;}} type="button" role="option" aria-selected={option.value===value} onClick={()=>{onChange(option.value);setOpen(false);}}><span><strong>{option.label}</strong>{option.detail&&<small>{option.detail}</small>}</span>{option.value===value&&<Check/>}</button>)}</div></PopoverContent></Popover></div>;
}
