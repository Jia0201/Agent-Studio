import { Children, forwardRef, isValidElement, useRef, useState, type ButtonHTMLAttributes, type ComponentPropsWithoutRef, type ElementRef, type InputHTMLAttributes, type TextareaHTMLAttributes, type ReactNode } from 'react';
import { displayError, serviceUnavailable } from '@/shared/api/errorMessage';
import { Check, ChevronDown, CircleAlert, LoaderCircle } from 'lucide-react';
import { Slot } from '@radix-ui/react-slot';
import * as PopoverPrimitive from '@radix-ui/react-popover';
import * as TooltipPrimitive from '@radix-ui/react-tooltip';
import * as SliderPrimitive from '@radix-ui/react-slider';
import * as DialogPrimitive from '@radix-ui/react-dialog';
import { cva, type VariantProps } from 'class-variance-authority';
import { clsx, type ClassValue } from 'clsx';
import { twMerge } from 'tailwind-merge';

export const cn = (...values: ClassValue[]) => twMerge(clsx(values));
const buttonVariants = cva('btn', { variants: { variant: { default: 'primary', outline: 'btn-outline', ghost: 'quiet' }, size: { default: '', icon: 'icon-btn', sm: 'small' } }, defaultVariants: { variant: 'outline', size: 'default' } });
export const Button = forwardRef<HTMLButtonElement, ButtonHTMLAttributes<HTMLButtonElement> & VariantProps<typeof buttonVariants> & { asChild?: boolean; loading?: boolean; loadingLabel?: string }>(({ className, variant, size, asChild = false, type = 'button', loading = false, loadingLabel, disabled, children, ...props }, ref) => {
  const Component = asChild ? Slot : 'button';
  return <Component ref={ref} type={asChild ? undefined : type} className={cn(buttonVariants({ variant, size }), className)} {...props} disabled={disabled||loading} aria-busy={loading||props['aria-busy']}>{!asChild&&(loading||loadingLabel)?<span className="button-states"><span className="button-content" aria-hidden={loading||undefined}>{children}</span><span className="button-progress" data-loading-label={loadingLabel??'处理中…'} aria-hidden={!loading}><LoaderCircle aria-hidden="true"/><span>{loading?(loadingLabel??'处理中…'):null}</span></span></span>:children}</Component>;
});
Button.displayName = 'Button';
export const Input = forwardRef<HTMLInputElement, InputHTMLAttributes<HTMLInputElement>>(({ className, ...props }, ref) => <input ref={ref} className={cn('input', className)} {...props} />);
Input.displayName = 'Input';
export const Textarea = forwardRef<HTMLTextAreaElement, TextareaHTMLAttributes<HTMLTextAreaElement>>(({ className, ...props }, ref) => <textarea ref={ref} className={cn('textarea', className)} {...props} />);
Textarea.displayName = 'Textarea';
export const Popover = PopoverPrimitive.Root;
export const Dialog = DialogPrimitive.Root;
export const DialogTrigger = DialogPrimitive.Trigger;
export const DialogTitle = DialogPrimitive.Title;
export const DialogDescription = DialogPrimitive.Description;
export const DialogClose = DialogPrimitive.Close;
type DialogContentProps = ComponentPropsWithoutRef<typeof DialogPrimitive.Content> & {
  presentation?: 'dialog' | 'sheet';
};
export const DialogContent = forwardRef<ElementRef<typeof DialogPrimitive.Content>, DialogContentProps>(
  ({ className, presentation = 'dialog', ...props }, ref) => (
    <DialogPrimitive.Portal>
      <DialogPrimitive.Overlay className="dialog-overlay" data-presentation={presentation} />
      <DialogPrimitive.Content ref={ref} className={cn('dialog-content', className)}
        data-presentation={presentation} {...props} />
    </DialogPrimitive.Portal>
  )
);
DialogContent.displayName='DialogContent';
export const PopoverTrigger = PopoverPrimitive.Trigger;
export const PopoverContent = forwardRef<ElementRef<typeof PopoverPrimitive.Content>, ComponentPropsWithoutRef<typeof PopoverPrimitive.Content>>(({ className, sideOffset=5, ...props }, ref) => <PopoverPrimitive.Portal><PopoverPrimitive.Content ref={ref} sideOffset={sideOffset} className={cn('popover-content',className)} {...props}/></PopoverPrimitive.Portal>);
PopoverContent.displayName = 'PopoverContent';
type SelectOption={value:string;label:string;disabled:boolean};
type SelectProps={children:ReactNode;value?:string|number;defaultValue?:string|number;disabled?:boolean;required?:boolean;className?:string;name?:string;'aria-label'?:string;onChange?:(event:{target:{value:string}})=>void;onValueChange?:(value:string)=>void};
export function Select({children,value,defaultValue,disabled,className,'aria-label':ariaLabel='选择选项',onChange,onValueChange}:SelectProps){
  const options:SelectOption[]=Children.toArray(children).flatMap(child=>isValidElement<{value?:string|number;disabled?:boolean;children?:ReactNode}>(child)&&child.type==='option'?[{value:String(child.props.value??''),label:Children.toArray(child.props.children).join(''),disabled:Boolean(child.props.disabled)}]:[]);
  const controlled=value!==undefined,[internal,setInternal]=useState(String(defaultValue??options[0]?.value??'')),current=String(controlled?value:internal);
  const [open,setOpen]=useState(false);const optionRefs=useRef<(HTMLButtonElement|null)[]>([]),selected=options.find(option=>option.value===current)??options.find(option=>!option.disabled);
  const choose=(next:string)=>{if(!controlled)setInternal(next);onValueChange?.(next);onChange?.({target:{value:next}});setOpen(false);};
  const move=(direction:1|-1)=>{const enabled=optionRefs.current.filter((node):node is HTMLButtonElement=>Boolean(node&&!node.disabled));if(!enabled.length)return;const index=enabled.indexOf(document.activeElement as HTMLButtonElement);enabled[(index+direction+enabled.length)%enabled.length]?.focus();};
  return <Popover open={open} onOpenChange={next=>{if(!next||!disabled)setOpen(next);}}><PopoverTrigger asChild><button type="button" className={cn('select-trigger',className)} aria-label={ariaLabel} aria-haspopup="listbox" aria-expanded={open} disabled={disabled}><span>{selected?.label||'请选择'}</span><ChevronDown/></button></PopoverTrigger><PopoverContent className="select-content" align="start" sideOffset={5} onOpenAutoFocus={event=>{event.preventDefault();requestAnimationFrame(()=>{const index=options.findIndex(option=>option.value===current&&!option.disabled);(index>=0?optionRefs.current[index]:optionRefs.current.find(node=>node&&!node.disabled))?.focus();});}}><div role="listbox" aria-label={`${ariaLabel}选项`} onKeyDown={event=>{if(event.key==='ArrowDown'){event.preventDefault();move(1);}else if(event.key==='ArrowUp'){event.preventDefault();move(-1);}else if(event.key==='Home'){event.preventDefault();optionRefs.current.find(node=>node&&!node.disabled)?.focus();}else if(event.key==='End'){event.preventDefault();[...optionRefs.current].reverse().find(node=>node&&!node.disabled)?.focus();}}}>{options.map((option,index)=><button ref={node=>{optionRefs.current[index]=node;}} key={`${option.value}-${index}`} type="button" role="option" aria-selected={option.value===current} disabled={option.disabled||disabled} onClick={()=>choose(option.value)}><span>{option.label}</span>{option.value===current&&<Check/>}</button>)}</div></PopoverContent></Popover>;
}
export function Tooltip({ content, children }: { content:ReactNode; children:ReactNode }) { return <TooltipPrimitive.Provider delayDuration={250}><TooltipPrimitive.Root delayDuration={250}><TooltipPrimitive.Trigger asChild>{children}</TooltipPrimitive.Trigger><TooltipPrimitive.Portal><TooltipPrimitive.Content sideOffset={8} className="tooltip-content">{content}</TooltipPrimitive.Content></TooltipPrimitive.Portal></TooltipPrimitive.Root></TooltipPrimitive.Provider>; }
export const Slider = forwardRef<ElementRef<typeof SliderPrimitive.Root>, ComponentPropsWithoutRef<typeof SliderPrimitive.Root>>(({ className,'aria-label':ariaLabel,...props },ref)=><SliderPrimitive.Root ref={ref} className={cn('slider',className)} aria-label={ariaLabel} {...props}><SliderPrimitive.Track className="slider-track"><SliderPrimitive.Range className="slider-range"/></SliderPrimitive.Track><SliderPrimitive.Thumb className="slider-thumb" aria-label={ariaLabel}/></SliderPrimitive.Root>);
Slider.displayName='Slider';
export function Field({ label, children, hint }: { label: string; children: ReactNode; hint?: string }) { return <label className="field"><span>{label}</span>{children}{hint && <small className="hint">{hint}</small>}</label>; }
export function Empty({ title, children }: { title: string; children?: ReactNode }) { return <div className="empty-state"><div className="empty-mark">∴</div><h2>{title}</h2><div className="hint">{children}</div></div>; }
export function ErrorMessage({ message }: { message?: string | null }) {
  if (!message) return null;
  const text = displayError(message);
  return <p className={cn('form-error', text === serviceUnavailable && 'form-error--service')} role="alert">
    <CircleAlert aria-hidden="true" /><span>{text}</span>
  </p>;
}

export function ActionStatus({active,label}:{active:boolean;label:string}){return active?<span className="action-status" role="status"><LoaderCircle aria-hidden="true"/>{label}</span>:null;}
