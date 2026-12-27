import { useState } from 'react';
import { useActivity, useResumeTask } from './activity';
import { ChevronLeft, ChevronRight, Inbox, RefreshCw, Search } from 'lucide-react';
import { Button, DateRangePicker, Input, Select, Tooltip } from '@/shared/ui';
import { useResourceLocation } from '@/features/resources/lib/useResourceLocation';
import { message, useCatalog, validId } from './api';
import { DocumentIcon } from './KnowledgeItems';
import { ActivityDetail, Status, modeName, stageName, when, duration, type Activity } from './ActivityDetail';
import './knowledge.css';
import './activity.css';
import './recall-range.css';

type Page = {items:Activity[];more?:boolean;cursor?:string};
// The monthly recall indices use Shanghai time, independent of the browser's zone.
const shanghaiDate = (time:number) => new Date(time+8*3600000).toISOString().slice(0,10);
const firstMinute = '2000-01-01T00:00';
const taskStatus = {processing:'加工中',pending:'排队中',paused:'待继续',ready:'已完成',failed:'失败',outdated:'已失效'};
const labels = {tasks:'加工任务',recalls:'召回记录'};
export default function KnowledgeActivity({kind}:{kind:keyof typeof labels}) {
  const catalog=useCatalog();
  const route=useResourceLocation();
  const record=route.query.get('record');
  const isTask=kind==='tasks';
  const label=labels[kind];
  const [base,setBase]=useState('');
  const [source,setSource]=useState('');
  const [status,setStatus]=useState('');
  const [text,setText]=useState('');
  const [term,setTerm]=useState('');
  const [range,setRange]=useState<{start:string;end:string}>();
  const today=shanghaiDate(Date.now());
  const lastMinute=today+'T23:59';
  const {start,end}=range ?? {start:today.slice(0,7)+'-01T00:00',end:lastMinute};
  const from=Date.parse(start+'+08:00');
  const to=Date.parse(end+'+08:00')+59999;
  const invalidRange=isTask ? '' : !Number.isFinite(from) || !Number.isFinite(to) ? '请选择开始时间和结束时间'
    : start<firstMinute || end>lastMinute ? '请选择 2000 年至今天的时间'
    : from>to ? '开始时间不能晚于结束时间' : '';
  const [pages,setPages]=useState<string[]>([]);
  const reset=()=>setPages([]);
  const request={baseId:base || undefined,...(isTask
    ? {text:term,status:status || undefined,offset:pages.length*20}
    : {source:source || undefined,from,to,query:term || undefined,cursor:pages.at(-1)})};
  const list=useActivity<Page>(kind,request,!record && !pages.length,!record && !invalidRange);
  const resume=useResumeTask();
  const managers=new Set(catalog.data?.items.filter(b=>b.canManage).map(b=>b.id));
  const names=new Map(catalog.data?.items.map(item=>[item.id,item.name]));
  const items=list.data?.items || [];
  const error=list.error || catalog.error;
  const placeholder=isTask ? '搜索文档名称' : '精确查找原始问题';
  if(record && validId(record) && validId(route.id)) return <ActivityDetail
    key={record} kind={kind} id={record} baseId={route.id} name={names.get(route.id)}
    month={route.query.get('month') || today.slice(0,7)}
    back={()=>route.change({resource:null,record:null,month:null},true)}/>;
  const open=(item:Activity)=>route.change({resource:item.baseId,record:item.id,month:isTask?null:item.month || shanghaiDate(item.time).slice(0,7)});
  return <section className="studio-directory kb-activity" aria-label={label}>
    <form className="studio-content-toolbar" onSubmit={event=>{event.preventDefault();setTerm(text.trim());reset();}}>
      <label className="studio-search-field">
        <Input aria-label={placeholder} type="search" maxLength={isTask?100:2048} placeholder={placeholder}
          value={text} onChange={event=>{setText(event.target.value);if(!event.target.value){setTerm('');reset();}}}/>
        <button className="ka-search" aria-label="搜索" type="submit"><Search size={16}/></button>
      </label>
      <Select aria-label="按知识库筛选" value={base||'all'} onValueChange={v=>{setBase(v==='all'?'':v);reset();}}>
        <option value="all">全部知识库</option>
        {catalog.data?.items.map(b=><option key={b.id} value={b.id}>{b.name}</option>)}
      </Select>
      {!isTask && <Select aria-label="召回来源" value={source||'all'} onValueChange={v=>{setSource(v==='all'?'':v);reset();}}>
        <option value="all">全部来源</option><option value="agent">Agent</option><option value="test">检索测试</option>
      </Select>}
      {isTask ? <>
        <Select aria-label="加工任务状态" value={status||'all'} onValueChange={v=>{setStatus(v==='all'?'':v);reset();}}>
          <option value="all">全部状态</option>
          {Object.entries(taskStatus).map(([key,value])=><option key={key} value={key}>{value}</option>)}
        </Select>
        <Tooltip content="刷新"><Button type="button" className="ka-refresh" aria-label="刷新" variant="outline" size="icon"
          disabled={list.isFetching} onClick={()=>{void catalog.refetch();void list.refetch();}}><RefreshCw/></Button></Tooltip>
      </> : <div className="ka-recall-range">
        <DateRangePicker precision="minute" label="召回时间范围" title="北京时间" today={today}
          min={firstMinute} max={lastMinute} start={start} end={end} required invalid={!!invalidRange}
          onChange={value=>{setRange(value);reset();}}/>
        {invalidRange && <small role="alert">{invalidRange}</small>}
      </div>}
    </form>
    <div className="studio-directory-scroll" key={JSON.stringify(request)}>
      <div className="ka-table" data-kind={kind}>
        <div className="ka-columns" aria-hidden="true">
          {(isTask ? ['文档','知识库','状态','加工进度','更新时间',''] : ['原始问题','知识库','来源','检索方式','结果','耗时','召回时间',''])
            .map(label=><span key={label}>{label}</span>)}
        </div>
        {!error && items.map(item=><div className="ka-line-item" key={item.id}>
          <button className="ka-row" type="button" onClick={()=>open(item)}>
          <span className="ka-title">{isTask && <DocumentIcon name={item.name}/>}
            <Tooltip content={isTask?item.name:item.query}><strong>{isTask?item.name:item.query}</strong></Tooltip>
          </span>
          <span className="ka-base">{names.get(item.baseId) || '—'}</span>
          {isTask ? <>
            <Status value={item.status}/>
            <span className="ka-progress">{item.position ? '空间内第 '+item.position+' 位' :
              <><progress max={100} value={item.status==='ready'?100:item.progress}/>{item.status==='processing'?stageName(item.stage)+' ':''}{item.status==='ready'?100:item.progress}%</>}</span>
          </> : <>
            <span>{item.source==='agent'?'Agent':'检索测试'}</span>
            <span>{modeName(item.mode)}</span>
            <Status value={item.status} count={item.count}/>
            <span>{duration(item.tookMs)}</span>
          </>}
          <time>{when(isTask?item.updated:item.time)}</time><ChevronRight aria-hidden="true" size={15}/>
          </button>
          {isTask && item.status==='paused' && managers.has(item.baseId) && item.generation && item.revision &&
            <Button className="ka-start" variant="outline" disabled={resume.pending || resume.unknown}
              onClick={()=>void resume.start(item.baseId,item.id,item.generation!,item.revision!)}>开始加工</Button>}
        </div>)}
      </div>
      {resume.error && <p role="alert" className="ka-warning">{resume.error}</p>}
      {invalidRange ? null : error ? <p role="alert" className="ka-empty">{message(error)}</p>
        : !items.length && <div className="ka-empty" role="status"><Inbox size={29}/>
          {list.isPending?'正在加载…':base||term||status||source||range||pages.length?'没有符合条件的记录':isTask?'暂无加工任务':'暂无召回记录'}
        </div>}
    </div>
    <nav className="ka-pages" aria-label={label+'分页'}>
      <Button size="icon" variant="ghost" aria-label="上一页" disabled={!pages.length} onClick={()=>setPages(p=>p.slice(0,-1))}><ChevronLeft/></Button>
      <span>第 {pages.length+1} 页</span>
      <Button size="icon" variant="ghost" aria-label="下一页" disabled={!list.data?.more&&!list.data?.cursor}
        onClick={()=>setPages(p=>[...p,list.data?.cursor || ''])}><ChevronRight/></Button>
    </nav>
  </section>;
}
