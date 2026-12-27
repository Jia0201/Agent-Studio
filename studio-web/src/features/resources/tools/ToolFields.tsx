import {useState} from 'react';
import {Pencil, Plus, Trash2} from 'lucide-react';
import {Button, Dialog, DialogContent, DialogDescription, DialogTitle, Field, Input, Select} from '@/shared/ui';
import {pathFields} from './ToolParams';
import {objectJson, pretty, type Config} from './toolsApi';

type Property={type:string; description?:string; items?:Property};
type Definition={properties?:Record<string,Property>; required?:string[]};
type Props={
  config:Config; schema:string; locked:boolean;
  onChange:(schema:string, before?:string, after?:string)=>void;
};
const scalar=['string','number','integer','boolean'];
const label=(field:Property)=>field.type==='array' ? (field.items?.type ?? 'string')+'[]' : field.type;

export function ToolFields({config,schema,locked,onChange}:Props) {
  const [editing,setEditing]=useState<string>();
  const [name,setName]=useState('');
  const [description,setDescription]=useState('');
  const [type,setType]=useState('string');
  const [required,setRequired]=useState(true);
  const [error,setError]=useState('');
  const paths=pathFields(config.url);
  const query=config.method==='GET'||config.method==='DELETE';
  const form=config.method==='POST' && !!config.contentType && config.contentType!=='application/json';
  const location=query?'Query':form?'表单':'JSON';
  let definition:Definition;
  try {
    definition=objectJson(schema);
    if ((definition.required!==undefined && !Array.isArray(definition.required)) ||
        (definition.properties!==undefined && (!definition.properties || typeof definition.properties!=='object'
          || Array.isArray(definition.properties) || Object.values(definition.properties).some(v=>!v || typeof v.type!=='string')))) throw new Error();
  } catch {return <p className="tt-error">请切换到 JSON Schema 修正入参定义。</p>;}
  const fields=definition.properties ?? {};
  const names=[...new Set([...paths,...Object.keys(fields)])];
  const inPath=paths.includes(name);
  const types=inPath||query ? scalar : [...scalar,...scalar.map(item=>item+'[]'),...(form?[]:['object'])];
  function edit(key='') {
    const field=Object.hasOwn(fields,key)?fields[key]:undefined;
    setName(key);setDescription(field?.description ?? '');setType(field?label(field):'string');
    setRequired(!key || paths.includes(key) || !!definition.required?.includes(key));
    setEditing(key);setError('');
  }
  function commit(before:string,after?:string) {
    if(locked)return;
    const next={...fields};
    const mandatory=new Set(definition.required);
    const previous=Object.hasOwn(next,before)?next[before]:undefined;
    if(before){delete next[before];mandatory.delete(before);}
    if(after!==undefined) {
      if(!/^[A-Za-z_][A-Za-z0-9_-]{0,63}$/.test(after))return setError('参数名以字母或下划线开头，最多 64 个字母、数字、下划线或连字符。');
      if(after===config.fileField || Object.hasOwn(next,after) || (inPath && after!==before))return setError('参数名已被使用。');
      if(!types.includes(type))return setError('请为当前请求方式选择合适的类型。');
      const property:Property=previous && label(previous)===type ? {...previous} : type.endsWith('[]')
        ? {type:'array',items:{type:type.slice(0,-2)}} : {type};
      if(description.trim())property.description=description.trim();
      else delete property.description;
      Object.defineProperty(next,after,{value:property,enumerable:true,configurable:true,writable:true});
      if(required||inPath)mandatory.add(after);
    }
    onChange(pretty({...definition,properties:next,required:Array.from(mandatory)}),before,after);
    setEditing(undefined);
  }
  return <div className="tt-definitions">
    <div className="tt-heading"><strong>{location} 参数</strong>
      <Button size="sm" variant="ghost" disabled={locked} onClick={()=>edit()}><Plus/>新增字段</Button>
    </div>
    {!names.length && <button type="button" className="tt-new-field" disabled={locked} onClick={()=>edit()}>
      <Plus/>添加第一个参数</button>}
    {names.map(key=>{
      const path=paths.includes(key);
      const field=Object.hasOwn(fields,key)?fields[key]:undefined;
      return <div className="tt-definition" key={key}>
        <div><strong>{key}</strong>{(path||definition.required?.includes(key)) && <sup>*</sup>}
          {field?.description && <small>{field.description}</small>}</div>
        <code>{field?label(field):'string'}</code><span>{path?'Path':location}</span>
        <Button size="icon" variant="ghost" disabled={locked} aria-label={'编辑参数 '+key} onClick={()=>edit(key)}><Pencil/></Button>
        <Button size="icon" variant="ghost" disabled={locked||path} aria-label={'删除参数 '+key}
          title={path?'在请求地址中修改路径参数':'删除参数'} onClick={()=>commit(key)}><Trash2/></Button>
      </div>;
    })}
    <Dialog open={editing!==undefined} onOpenChange={open=>{if(!open)setEditing(undefined);}}>
      <DialogContent className="tt-modal tt-confirm tt-field-dialog">
        <DialogTitle>{editing?'编辑参数':'新增字段'}</DialogTitle>
        <DialogDescription className="sr-only">定义智能体调用时传入的字段。</DialogDescription>
        <Field label="参数名"><Input value={name} disabled={!!editing && paths.includes(editing)} maxLength={64}
          placeholder="例如 orderId" onChange={e=>{setName(e.target.value.trim());setError('');}}/></Field>
        <Field label="类型"><Select aria-label="字段类型" value={type} onValueChange={setType}>
          {types.map(t=><option value={t} key={t}>{t}</option>)}
        </Select></Field>
        <Field label="说明"><Input placeholder="可选" value={description} onChange={e=>setDescription(e.target.value)}/></Field>
        <label><input type="checkbox" disabled={inPath} checked={required||inPath} onChange={e=>setRequired(e.target.checked)}/> 必填</label>
        {error && <p role="alert" className="tt-error">{error}</p>}
        <div className="dialog-actions"><Button onClick={()=>setEditing(undefined)}>取消</Button>
          <Button variant="default" onClick={()=>commit(editing ?? '',name)}>确定</Button></div>
      </DialogContent>
    </Dialog>
  </div>;
}
