import { useId, useRef, useState } from 'react';
import { HelpCircle } from 'lucide-react';
import { Popover, PopoverContent, PopoverTrigger } from '../../../packages/ui/index';

export function HelpTooltip({ label, content }: { label:string; content:string }) {
  const [open,setOpen]=useState(false);const id=useId();const pointerFocus=useRef(false);
  return <Popover open={open} onOpenChange={setOpen}><PopoverTrigger asChild><button type="button" className="help-trigger" aria-label={`${label}说明`} aria-describedby={open?id:undefined} onMouseEnter={()=>setOpen(true)} onMouseLeave={()=>setOpen(false)} onPointerDown={()=>{pointerFocus.current=true;}} onFocus={()=>{if(!pointerFocus.current)setOpen(true);pointerFocus.current=false;}} onBlur={()=>setOpen(false)}><HelpCircle/></button></PopoverTrigger><PopoverContent id={id} role="tooltip" className="help-popover" side="top" align="start" onOpenAutoFocus={event=>event.preventDefault()} onCloseAutoFocus={event=>event.preventDefault()} onMouseEnter={()=>setOpen(true)} onMouseLeave={()=>setOpen(false)}>{content}</PopoverContent></Popover>;
}
