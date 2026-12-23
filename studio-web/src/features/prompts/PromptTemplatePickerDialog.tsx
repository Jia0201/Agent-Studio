import { useEffect, useMemo, useState } from 'react';
import { DirectoryPagination } from '@/shared/ui/DirectoryPagination';
import { usePromptDirectory } from './usePromptDirectory';
import { useQueryClient } from '@tanstack/react-query';
import { Check, Plus, X } from 'lucide-react';
import { Button, Dialog, DialogContent, DialogDescription, DialogTitle, ErrorMessage, Field, Input, Select, Textarea, Tooltip } from '@/shared/ui';
import { errorText, formatDate } from '@/shared/api/client';
import { MarkdownMessage } from '@/shared/ui/MarkdownMessage';
import { PromptTemplateEditorDialog } from './PromptTemplateEditorDialog';
import { identifyVariables, promptOperations, renderPrompt, type PromptOperation, type PromptSnapshot, type PromptTemplate } from '@/shared/lib/promptTypes';
import '@/shared/styles/prompts.css';

type InsertMode='replace'|'insert'|'append';
export function PromptTemplatePickerDialog({open,onOpenChange,operation,currentValue,selectionStart,selectionEnd,system=false,onApply}:{open:boolean;onOpenChange:(open:boolean)=>void;operation:PromptOperation;currentValue:string;selectionStart?:number;selectionEnd?:number;system?:boolean;onApply:(value:string,snapshot:PromptSnapshot)=>void}) {
  const client=useQueryClient();
  const [search,setSearch]=useState(''),[category,setCategory]=useState(''),[selected,setSelected]=useState<PromptTemplate|null>(null),[values,setValues]=useState<Record<string,string>>({}),[creating,setCreating]=useState(false),[mode,setMode]=useState<InsertMode>(currentValue?(system?'append':'insert'):'replace');
  const { query, pagination, resetPage } = usePromptDirectory({ search, category, operation, enabled: open });
  useEffect(()=>{if(open){setSelected(null);setValues({});resetPage();setMode(currentValue?(system?'append':'insert'):'replace');}},[open,currentValue,system,resetPage]);
  const categories=useMemo(()=>[...new Set([category,...(query.data?.items.map(item=>item.category)??[])].filter(Boolean))],[category,query.data]);
  const variables=selected?identifyVariables(selected.content,selected.variables):[];
  const invalid=variables.some(variable=>variable.required&&!values[variable.name]?.trim());
  const rendered=selected?renderPrompt(selected.content,values):'';
  const apply=()=>{if(!selected||invalid)return;const start=selectionStart??currentValue.length,end=selectionEnd??start;const value=mode==='replace'?rendered:mode==='append'?`${currentValue}${currentValue?'\n':''}${rendered}`:`${currentValue.slice(0,start)}${rendered}${currentValue.slice(end)}`;onApply(value,{promptTemplateId:selected.id,promptTemplateVersion:selected.currentVersion,promptTemplateVariables:values,renderedPrompt:rendered});onOpenChange(false);};
  const select=(template:PromptTemplate)=>{setSelected(template);setValues(Object.fromEntries(identifyVariables(template.content,template.variables).map(variable=>[variable.name,variable.defaultValue])));};
  const emptyTitle=search||category?'没有找到符合条件的提示词':'当前场景还没有可用提示词';
  return <><Dialog open={open} onOpenChange={onOpenChange}><DialogContent className="prompt-picker-dialog">
    <header className="prompt-dialog-heading"><DialogTitle>选择提示词</DialogTitle><DialogDescription className="sr-only">选择当前场景可用的提示词并插入输入框</DialogDescription><Tooltip content="关闭"><Button size="icon" variant="ghost" aria-label="关闭提示词选择" onClick={()=>onOpenChange(false)}><X/></Button></Tooltip></header>
    <div className="prompt-picker-filters"><Input aria-label="搜索提示词" placeholder="搜索提示词" value={search} onChange={event=>{setSearch(event.target.value);resetPage();setSelected(null);}}/><Select aria-label="提示词场景" value={operation} disabled><option value={operation}>{promptOperations[operation]}</option></Select><Select aria-label="提示词分类" value={category} onChange={event=>{setCategory(event.target.value);resetPage();setSelected(null);}}><option value="">全部分类</option>{categories.map(value=><option key={value} value={value}>{value}</option>)}</Select></div>
    <main className="prompt-picker-scroll" key={pagination.page + '/' + pagination.pageSize}>{!selected?<><ErrorMessage message={query.error?errorText(query.error):undefined}/>{query.isPending?<div className="prompt-picker-skeleton" aria-label="正在加载提示词">{[1,2,3].map(item=><span key={item}/>)}</div>:query.isError?<div className="prompt-picker-empty"><p>提示词加载失败</p><Button onClick={()=>void query.refetch()}>重新加载</Button></div>:query.data?.items.length?<div className="prompt-picker-list">{query.data.items.map(template=><button type="button" key={template.id} className="prompt-picker-item" onClick={()=>select(template)}><span><strong>{template.name}</strong><small>{template.description||template.content.slice(0,100)}</small></span><span className="prompt-picker-meta">{promptOperations[operation]} · {template.variables.length} 个变量 · {formatDate(template.updatedAt)}</span><Check/></button>)}</div>:<div className="prompt-picker-empty"><p>{emptyTitle}</p><Button variant="default" onClick={()=>setCreating(true)}><Plus/>新建提示词</Button></div>}</>:<div className="prompt-picker-preview"><Button variant="ghost" onClick={()=>setSelected(null)}>返回提示词列表</Button><h3>{selected.name}</h3>{variables.length>0&&<PromptVariableForm variables={variables} values={values} onChange={setValues}/>}<h4>内容预览</h4><div className="prompt-preview"><MarkdownMessage text={rendered}/></div>{invalid&&<p className="form-error" role="alert">请填写全部必填变量后再插入。</p>}{currentValue&&<div className="prompt-insert-modes" role="group" aria-label="插入方式">{system?<><button type="button" className={mode==='append'?'active':''} onClick={()=>setMode('append')}>追加到末尾</button><button type="button" className={mode==='replace'?'active':''} onClick={()=>setMode('replace')}>替换当前系统提示词</button></>:<><button type="button" className={mode==='insert'?'active':''} onClick={()=>setMode('insert')}>插入到光标位置</button><button type="button" className={mode==='replace'?'active':''} onClick={()=>setMode('replace')}>替换当前内容</button></>}</div>}</div>}</main>
    <div>
      {!selected && <DirectoryPagination {...pagination}/>}
      <footer className="prompt-dialog-footer"><Button onClick={()=>onOpenChange(false)}>取消</Button><Button variant="default" disabled={!selected||invalid} onClick={apply}>确认插入</Button></footer>
    </div>
  </DialogContent></Dialog>{creating&&<PromptTemplateEditorDialog initialOperation={operation} onClose={()=>setCreating(false)} onSaved={()=>{void client.invalidateQueries({queryKey:['prompt-templates']});setCreating(false);}}/>}</>;
}

export function PromptVariableForm({variables,values,onChange}:{variables:ReturnType<typeof identifyVariables>;values:Record<string,string>;onChange:(values:Record<string,string>)=>void}) {
  return <div className="prompt-variable-form">{variables.map(variable=><Field key={variable.name} label={`${variable.displayName||variable.name}${variable.required?' *':''}`} hint={variable.description}><Textarea aria-label={variable.displayName||variable.name} required={variable.required} value={values[variable.name]??''} onChange={event=>onChange({...values,[variable.name]:event.target.value})}/></Field>)}</div>;
}
