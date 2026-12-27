import {useState} from 'react';
import {Plus, X} from 'lucide-react';
import {Button, Input, Select, Textarea} from '@/shared/ui';
import {objectJson, pretty, type Config} from './toolsApi';

type Props = {
  config: Config;
  schema: string;
  value: string;
  onChange: (newValue: string) => void;
  locked: boolean;
  onDefine?: () => void;
};
type Fields = Record<string, unknown>;
type Row = {
  name: string;
  text: string;
  type: string;
  required: boolean;
  fixed: boolean;
  array: boolean;
  present: boolean;
};
type Draft = {key:string; value:string; rows:Row[]; body:string; error?:string};
const blankRow=():Row=>({name:'',text:'',fixed:false,required:false,array:false,present:false,type:'string'});

export function pathFields(url = ''): string[] {
  const path = url.split(/[?#]/, 1)[0].replace(/^[^/]+:\/\/[^/]*/, '');
  return [...new Set(Array.from(path.matchAll(/\/\{([A-Za-z_][A-Za-z0-9_-]{0,63})\}(?=\/|$)/g), m => m[1]))];
}

function record(value: unknown): Fields {
  return value && typeof value === 'object' && !Array.isArray(value) ? value as Fields : {};
}
function parse(text: string) {
  try { return objectJson(text); } catch { return undefined; }
}
function initialRows(names: string[], input: Fields, properties: Fields, required: Set<string>, form: boolean): Row[] {
  return names.flatMap(name => {
    const value = Object.hasOwn(input,name) ? input[name] : undefined;
    const fixed = Object.hasOwn(properties,name);
    const field = fixed ? record(properties[name]) : {};
    const array = form && (field.type === 'array' || !fixed && Array.isArray(value));
    const type = array ? record(field.items).type : field.type;
    const items = array && Array.isArray(value) ? value : [value];
    return (items.length ? items : [undefined]).map(item => ({
      name, fixed, required:required.has(name), array, present:item !== undefined,
      text:item == null ? '' : typeof item === 'object' ? JSON.stringify(item) : String(item),
      type:typeof type === 'string' ? type : item == null ? 'string' : typeof item,
    }));
  });
}

function convert(row: Row) {
  if (row.type === 'boolean') return row.text === 'true';
  if (row.type === 'number' || row.type === 'integer') {
    const n = Number(row.text);
    if (row.text.trim() && Number.isFinite(n) && (row.type !== 'integer' || Number.isInteger(n))) return n;
  }
  return row.text;
}

function ValueInput({row, label, locked, set}: {
  row:Row; label:string; locked:boolean; set:(text:string)=>void;
}) {
  const hint = !row.fixed ? '参数值' : row.required ? '必填' : '选填';
  if (row.type === 'boolean') return <Select aria-label={label} disabled={locked} value={row.text} onValueChange={set}>
    <option value="">{hint}</option><option value="true">true</option><option value="false">false</option>
  </Select>;
  const numeric = row.type === 'integer' || row.type === 'number';
  return <Input aria-label={label} aria-required={row.required} disabled={locked} value={row.text} placeholder={hint}
    inputMode={numeric?'decimal':'text'} onChange={e=>set(e.target.value)}/>;
}

export function ToolParams({config,schema,value,onChange,locked,onDefine}:Props) {
  const http = config.kind === 'http';
  const paths = http ? pathFields(config.url) : [];
  const query = http && (config.method === 'GET' || config.method === 'DELETE');
  const form = http && config.method === 'POST' && !!config.contentType && config.contentType !== 'application/json';
  const json = !query && !form;
  const title = query ? 'Query 参数' : form ? '表单字段' : http ? 'JSON 请求体' : '测试入参';
  const definition = parse(schema) ?? {};
  const props = record(definition.properties);
  const required = new Set<string>(Array.isArray(definition.required) ? definition.required : []);
  const allowExtra = definition.additionalProperties !== false;
  const key = JSON.stringify([schema,title,paths,config.fileField]);
  const [draft,setDraft] = useState<Draft>();
  const current = draft?.key === key && draft.value === value ? draft : undefined;
  const input = parse(value);
  const args = input ?? {};
  const names = [...new Set([...Object.keys(props),...Object.keys(args)])].filter(name=>!paths.includes(name));
  const seeded = current?.rows ?? [
    ...initialRows(paths,args,props,new Set(paths),false).map(row=>({...row,fixed:true})),
    ...initialRows(json ? [] : names,args,props,required,form),
  ];
  const rows = !json && allowExtra && seeded.length===paths.length ? [...seeded,blankRow()] : seeded;
  const body = current?.body ?? (input && paths.length
    ? pretty(Object.fromEntries(Object.entries(input).filter(([name])=>!paths.includes(name)))) : value);

  function update(next:Row[], text=body) {
    if (locked) return;
    const fields:Fields = Object.create(null);
    let error = '';
    for (const [i,row] of next.entries()) {
      if (!row.name && !row.present) continue;
      if (!/^[A-Za-z_][A-Za-z0-9_-]{0,63}$/.test(row.name)) {error='请填写有效的参数名。';break;}
      if (i >= paths.length && paths.includes(row.name)) {error='参数名与路径参数重复。';break;}
      if (!row.fixed && !allowExtra) {error='请移除未在入参中定义的参数。';break;}
      if (!row.fixed && Object.hasOwn(props,row.name)) {error='请使用已有的同名参数。';break;}
      if (!row.present) {
        if (row.array && row.required && !Object.hasOwn(fields,row.name)) fields[row.name]=[];
        continue;
      }
      const item = convert(row);
      if (Object.hasOwn(fields,row.name)) {
        if (!form || row.fixed && !row.array) {error='参数名重复。';break;}
        const previous=fields[row.name];
        if (Array.isArray(previous)) previous.push(item);
        else fields[row.name]=[previous,item];
      } else fields[row.name] = row.array ? [item] : item;
    }
    let output = pretty(fields);
    if (json) {
      const parsed = parse(text);
      if (parsed && paths.some(name=>Object.hasOwn(parsed,name))) error='请在路径参数中填写对应值，勿在请求体中重复填写。';
      output = !parsed || !paths.length ? text : pretty({...fields,...parsed});
    }
    // Retain half-entered numbers and invalid JSON locally without submitting a stale argument set.
    if (error) output = '';
    setDraft({key,value:output,rows:next,body:text,error});
    onChange(output);
  }
  function patch(i:number,change:Partial<Row>) {
    update(rows.map((row,index)=>index===i?{...row,...change}:row));
  }
  function add() {
    if (!allowExtra) return onDefine?.();
    update([...rows,blankRow()]);
  }
  function group(label:string,start:number,end:number,path=false) {
    const groupRows=rows.slice(start,end);
    const counts=new Map<string,number>();
    const orderByRow=groupRows.map(({name})=>{
      const position=(counts.get(name)??0)+1;
      counts.set(name,position);
      return position;
    });
    return <section className="tt-params" aria-label={label}>
      <div className="tt-heading"><strong>{label}</strong>
        {!path && (allowExtra || onDefine) && <Button size="sm" variant="ghost" disabled={locked} onClick={add}>
          <Plus/>添加参数</Button>}
      </div>
      {groupRows.map((row,index)=>{
        const i=start+index;
        const count=counts.get(row.name)??1;
        const order=row.array || row.name && count>1 ? ' '+orderByRow[index] : '';
        const name=row.name || String(index+1);
        const stale=!allowExtra && !row.fixed;
        const canRepeat=form && !path && !stale && (row.array || !row.fixed) && !!row.name;
        const canRemove=!path && (!row.fixed || count>1 || !row.required && row.present);
        return <div className="tt-param-row" key={index}>
          {row.fixed ? <span className="tt-param-name" title={row.name}>{row.name}{row.required && <sup>*</sup>}</span>
            : <Input className="tt-param-name" aria-label={'参数名 '+(index+1)} placeholder="参数名"
                value={row.name} disabled={locked || stale} onChange={e=>patch(i,{name:e.target.value})}/>}
          <ValueInput row={row} locked={locked || stale} label={label+' '+name+order}
            set={text=>patch(i,{text,present:text!==''})}/>
          <div className="tt-param-actions">
            {canRepeat && orderByRow[index]===count && <Button variant="ghost" size="icon" aria-label={'添加值 '+name}
              title="添加同名值" disabled={locked} onClick={()=>{
                const more=rows.map(item=>item===row?{...row,array:true}:item);
                more.splice(i+1,0,{...row,array:true,text:'',present:false});
                update(more);
              }}><Plus/></Button>}
            {canRemove && <Button variant="ghost" size="icon" aria-label={'移除参数 '+name+order}
              title="移除" disabled={locked} onClick={()=>{
                if (row.fixed && count===1) patch(i,{text:'',present:false});
                else update(rows.filter((_,n)=>n!==i));
              }}><X/></Button>}
          </div>
        </div>;
      })}
    </section>;
  }
  return <>
    {paths.length>0 && group('路径参数',0,paths.length,true)}
    {json ? <section className="tt-params" aria-label={http ? title : undefined}>
      <div className="tt-heading"><label htmlFor="tt-args">{title}</label></div>
      <Textarea id="tt-args" aria-label="测试入参" spellCheck={false} disabled={locked} rows={7}
        value={body} onChange={e=>update(rows,e.target.value)}/>
    </section> : group(title,paths.length,rows.length)}
    {current?.error && <p className="tt-param-error" role="alert">{current.error}</p>}
  </>;
}
