import {useEffect,useState} from 'react';
import {Check,ChevronLeft,ChevronRight,Search,X} from 'lucide-react';
import {Button,Dialog,DialogContent,DialogDescription,DialogTitle,Input} from '../../../../workbench-ui';
import {NameText} from '../../../NameText';
import {HomeThumbnail} from './HomeThumbnail';
import type {HomeChoice} from './types';

export function HomePicker({open,homes,selectedId,loading,error,onSelect,onClose,onManage,onRetry}:{open:boolean;homes:HomeChoice[];selectedId:string;loading:boolean;error?:string;onSelect:(id:string)=>void;onClose:()=>void;onManage:()=>void;onRetry:()=>void}){
 const [search,setSearch]=useState(''),[selected,setSelected]=useState(selectedId),[page,setPage]=useState(0);
 useEffect(()=>{if(open){setSelected(selectedId);setSearch('');setPage(0);}},[open,selectedId]);
 const items=homes.filter(home=>home.document.name.toLowerCase().includes(search.toLowerCase())),last=Math.max(0,Math.ceil(items.length/6)-1),current=Math.min(page,last),choice=homes.find(home=>home.id===selected);
 return <Dialog open={open} onOpenChange={value=>{if(!value)onClose();}}><DialogContent className="ex-dialog ex-home-picker"><header><DialogTitle>选择首页</DialogTitle><Button variant="ghost" size="icon" aria-label="关闭首页选择" onClick={onClose}><X/></Button></header><DialogDescription className="sr-only">选择首页仅修改当前体验配置，原首页模板保持不变。</DialogDescription><div className="ex-picker-tools"><label className="studio-search-field"><Search/><Input aria-label="搜索首页" placeholder="搜索首页名称" value={search} onChange={event=>{setSearch(event.target.value);setPage(0);}}/></label><Button variant="ghost" onClick={onManage}>管理首页模板</Button></div>
 <div className="ex-home-grid">{loading?<p role="status">正在读取首页…</p>:error?<div role="alert"><p>{error}</p><Button onClick={onRetry}>重新读取</Button></div>:items.length?items.slice(current*6,current*6+6).map(home=><button key={home.id} className="ex-home-choice" type="button" aria-label={home.document.name} aria-pressed={selected===home.id} disabled={!home.available} onClick={()=>setSelected(home.id)}><HomeThumbnail home={home}/><span><NameText name={home.document.name}/>{selected===home.id&&<Check/>}</span><small>{home.available?'已发布':'尚未发布'}</small></button>):<p role="status">{search?'没有匹配的首页':'暂无可选择的首页'}</p>}</div>
 <footer><div className="ex-pagination"><span>共 {items.length} 项</span><Button size="icon" aria-label="首页上一页" disabled={current===0} onClick={()=>setPage(current-1)}><ChevronLeft/></Button><span>{current+1} / {last+1}</span><Button size="icon" aria-label="首页下一页" disabled={current>=last} onClick={()=>setPage(current+1)}><ChevronRight/></Button></div><span className="studio-toolbar-spacer"/><Button onClick={onClose}>取消</Button><Button variant="default" disabled={!choice?.available} onClick={()=>{onSelect(selected);onClose();}}>使用所选首页</Button></footer></DialogContent></Dialog>;
}
