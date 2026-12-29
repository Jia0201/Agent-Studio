import { useRef, useState } from 'react';
import { Anchor } from '@radix-ui/react-popover';
import { CalendarDays, ChevronLeft, ChevronRight, X } from 'lucide-react';
import { Button, Popover, PopoverContent, PopoverTrigger, Select } from './primitives';
import './date-range-picker.css';

type Range = { start:string; end:string };
type Side = keyof Range;
type Props = Range & {
  onChange: (value:Range) => void;
  label?: string;
  precision?: 'day' | 'minute';
  min?: string;
  max?: string;
  today?: string;
  required?: boolean;
  invalid?: boolean;
  title?: string;
};

const pad = (n:number) => String(n).padStart(2,'0');
const keyOf = (date:Date) => date.toISOString().slice(0,10);
const shift = (day:string, by:number) => keyOf(new Date(Date.parse(day) + by*86400000));
const localToday = () => {
  const now = new Date();
  return [now.getFullYear(),pad(now.getMonth()+1),pad(now.getDate())].join('-');
};
export function validDay(day:string) {
  return /^\d{4}-\d{2}-\d{2}$/.test(day) && Number.isFinite(Date.parse(day)) && keyOf(new Date(day)) === day;
}

// Calendar arithmetic uses date-only keys. Conversion to the API's time zone belongs to each caller.
export function DateRangePicker({start,end,onChange,label='日期范围',precision='day',min='',max='',
  today=localToday(),required=false,invalid=false,title}: Props) {
  const timed = precision === 'minute';
  const [open,setOpen] = useState(false);
  const [side,setSide] = useState<Side>('start');
  const [draft,setDraft] = useState<Range>({start,end});
  const [month,setMonth] = useState(today.slice(0,7));
  const [edit,setEdit] = useState<{key:Side; value:string}>();
  const field = useRef<HTMLDivElement>(null);
  const values = {start,end};
  const first = month + '-01';
  const [year, mm] = month.split('-').map(Number);
  const last = keyOf(new Date(Date.UTC(year,mm,0)));
  const firstDay = shift(first,-((new Date(first).getUTCDay()+6)%7));
  const missing = (value:string) => required && !value;
  const invalidDraft = missing(draft.start) || missing(draft.end) ||
    !!(draft.end && draft.start > draft.end) ||
    [draft.start,draft.end].some(v=>v && (v<min || (max && v>max)));
  const suffix = (key:Side) => timed ? key === 'start' ? 'T00:00' : 'T23:59' : '';
  const choose = (key:Side) => {
    if (!open) setDraft(values);
    const value = open ? draft : values;
    setSide(key);
    setMonth((value[key] || value.start || value.end || today).slice(0,7));
    setOpen(true);
  };
  const apply = (value:Range) => {
    setOpen(false);
    setEdit(undefined);
    onChange(value);
  };
  const pick = (day:string) => {
    const value = day + (draft[side].slice(10) || suffix(side));
    if (side === 'start') {
      setDraft({start:value, end:draft.end && draft.end < value ? '' : draft.end});
      setSide('end');
    } else if (draft.start && day < draft.start.slice(0,10)) {
      setDraft({start:day + draft.start.slice(10),end:''});
    } else setDraft({...draft,end:value});
    setMonth(day.slice(0,7));
  };
  const changeMonth = (date:string) => setMonth(date.slice(0,7));
  function input(key:Side) {
    const name = (key === 'start' ? '开始' : '结束') + (timed ? '时间' : '日期');
    const shown = open ? draft : values;
    return <input type="text" aria-label={name} placeholder={name} autoComplete="off"
      aria-invalid={invalid} aria-expanded={open && side === key} aria-haspopup="dialog"
      className={open && side === key ? 'is-active' : ''} maxLength={timed ? 16 : 10}
      value={edit?.key === key ? edit.value : shown[key].replace('T',' ')}
      onClick={() => choose(key)} onKeyDown={event => {
        if (event.key === 'ArrowDown') {event.preventDefault(); choose(key);}
        if (event.key === 'Enter') {event.preventDefault(); event.currentTarget.blur();}
        if (event.key === 'Escape') {setEdit(undefined);setOpen(false);}
      }}
      onBlur={() => setEdit(undefined)}
      onChange={event => {
        const text = event.target.value;
        const value = text.replace(' ','T');
        const valid = validDay(value.slice(0,10)) && (timed ? /^T([01]\d|2[0-3]):[0-5]\d$/.test(value.slice(10)) : value.length === 10);
        const boundOk = (!value && !required) || (valid && value>=min && (!max || value<=max));
        if (boundOk) {
          const next = {...shown,[key]:value};
          if (open) { setDraft(next); setEdit(undefined); }
          else apply(next);
        } else {
          setEdit({key,value:text});
        }
      }}/>;
  }
  const active = draft[side];
  return <Popover open={open} onOpenChange={next=>next ? choose('start') : setOpen(false)}>
    <Anchor asChild>
      <div ref={field} className="studio-range" data-precision={precision} role="group" aria-label={label} title={title} aria-invalid={invalid}>
        <PopoverTrigger asChild><button type="button" aria-label={'选择'+label}><CalendarDays size={16}/></button></PopoverTrigger>
        {input('start')}<span>至</span>{input('end')}
        {!required && (start || end) && <button type="button" aria-label={'清除'+label} onClick={()=>apply({start:'',end:''})}><X size={14}/></button>}
      </div>
    </Anchor>
    <PopoverContent className="studio-calendar" aria-label={label} align="start" collisionPadding={10}
      onInteractOutside={event=>{if(field.current?.contains(event.target as Node))event.preventDefault();}}
      onOpenAutoFocus={event=>event.preventDefault()}>
      <div className="sc-shortcuts">
        {(['今天','近 7 天','近 30 天','本月'] as const).map((text,i)=>{
          const since = [today,shift(today,-6),shift(today,-29),today.slice(0,7)+'-01'][i];
          const range = {start:since + suffix('start'), end:today + suffix('end')};
          return <button key={text} type="button" disabled={range.start<min || !!max && range.end>max}
            onClick={()=>apply(range)}>{text}</button>;
        })}
      </div>
      <div className="sc-month">
        <button type="button" aria-label="上个月" disabled={!!min && first<=min.slice(0,10)} onClick={()=>changeMonth(shift(first,-1))}><ChevronLeft size={16}/></button>
        <strong aria-live="polite">{year} 年 {mm} 月</strong>
        <button type="button" aria-label="下个月" disabled={!!max && last>=max.slice(0,10)} onClick={()=>changeMonth(shift(last,1))}><ChevronRight size={16}/></button>
      </div>
      <div className="sc-days">
        {[...'一二三四五六日'].map(label=><span key={label}>{label}</span>)}
        {Array.from({length:42},(_,i)=>{
          const day = shift(firstDay,i);
          const a = draft.start.slice(0,10), b = draft.end.slice(0,10);
          return <button type="button" key={day} aria-label={day} aria-pressed={day===a || day===b}
            aria-current={day===today ? 'date' : undefined} data-other={!day.startsWith(month)}
            data-between={!!a && day>a && day<b} disabled={day<min.slice(0,10) || !!max && day>max.slice(0,10)}
            onClick={()=>pick(day)}>{Number(day.slice(-2))}</button>;
        })}
      </div>
      <div className="sc-fields">
        {(['start','end'] as const).map(k=><button type="button" key={k} aria-pressed={side===k}
          onClick={()=>choose(k)}>{draft[k].replace('T',' ') || (k==='start' ? '开始日期' : '结束日期')}</button>)}
      </div>
      {timed && active && <div className="sc-time">
        <span>{side==='start' ? '开始时间' : '结束时间'}</span>
        <Select aria-label="小时" value={active.slice(11,13)} onValueChange={v=>setDraft({...draft,[side]:active.slice(0,11)+v+active.slice(13)})}>
          {Array.from({length:24},(_,i)=><option key={i} value={pad(i)}>{pad(i)}</option>)}
        </Select>
        <span>:</span>
        <Select aria-label="分钟" value={active.slice(14)} onValueChange={v=>setDraft({...draft,[side]:active.slice(0,14)+v})}>
          {Array.from({length:60},(_,i)=><option key={i} value={pad(i)}>{pad(i)}</option>)}
        </Select>
      </div>}
      <footer>
        {draft.end && draft.start>draft.end && <small role="alert">结束时间早于开始时间</small>}
        <Button type="button" size="sm" variant="ghost" onClick={()=>setOpen(false)}>取消</Button>
        <Button type="button" size="sm" disabled={!!invalidDraft} onClick={()=>apply(draft)}>确定</Button>
      </footer>
    </PopoverContent>
  </Popover>;
}
