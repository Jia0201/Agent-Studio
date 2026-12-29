import { useMemo, useRef, useState } from 'react';
import { ArrowUpRight, ChevronDown, Library, Search, X } from 'lucide-react';
import { Button, Input, StudioQueryError } from '@/shared/ui';
import { commitStudioLocation } from '@/router';
import { useResourceLocation } from '@/features/resources/lib/useResourceLocation';
import { message, useCatalog, useDetail, useScopeKey, type Base, type Detail } from './api';
import { BookIcon } from './KnowledgeItems';
import { GraphInspector } from './GraphInspector';
import GraphViewport from './GraphViewport';
import { buildGraph, names, neighbors, normalize, sceneFor, type Graph } from './graphScene';
import { useGraph } from './useGraph';
import './knowledge.css';
import './knowledge-graph.css';

export default function KnowledgeGraph() {
  const catalog = useCatalog();
  const scope = useScopeKey();
  const route = useResourceLocation();
  const [filter,setFilter]=useState('');
  const [open,expand]=useState(false);
  if (catalog.isPending) return <div className="kb-state" role="status">正在读取知识库…</div>;
  if (catalog.isError) return <StudioQueryError error={message(catalog.error)} retry={catalog.refetch} busy={catalog.isFetching}/>;
  const all=catalog.data.items;
  const base=all.find(b=>b.id===route.id) ?? all[0];
  const needle=normalize(filter);
  const visible=all.filter(b=>normalize(b.name+' '+(b.knowledgeId || b.id)).includes(needle));
  if (!base) return <div className="kb-state"><Library/>暂无可访问的知识库</div>;
  return <section className="kg-page" aria-label="知识图谱">
    <div className="kg-workspace">
      <aside className="kg-library" data-open={open}>
        <h2>知识库 <small>{all.length}</small></h2>
        <Button className="kg-switch" variant="ghost" aria-expanded={open} onClick={()=>expand(!open)}>
          <BookIcon id={base.id}/><span>{base.name}</span><ChevronDown/>
        </Button>
        <div className="kg-drawer">
          <label className="studio-search-field kg-search">
            <Search/><Input type="search" value={filter} placeholder="搜索知识库" aria-label="搜索知识库"
              onChange={e=>setFilter(e.target.value)}/>
          </label>
          <nav aria-label="知识库列表">
            {visible.map(b=><button type="button" key={b.id} aria-current={b.id===base.id}
              onClick={()=>{expand(false);route.change({resource:b.id},true);}}>
              <BookIcon id={b.id}/><span title={b.name}>{b.name}</span>
              <small aria-label={b.documentCount+' 份文档'}>{b.documentCount}</small>
            </button>)}
            {!visible.length && <p>没有匹配的知识库</p>}
          </nav>
        </div>
      </aside>
      <LibraryGraph key={[...scope,base.id].join('/')} base={base}/>
    </div>
  </section>;
}

function LibraryGraph({base}:{base:Base}) {
  const detail=useDetail(base.id);
  if (detail.isError) return <StudioQueryError error={message(detail.error)} retry={detail.refetch} busy={detail.isFetching}/>;
  if (detail.isPending || detail.data.base.id!==base.id) return <p className="kb-state" role="status">正在读取文档…</p>;
  return <GraphBoard detail={detail.data}/>;
}

function GraphBoard({detail}:{detail:Detail}) {
  const {base,documents}=detail;
  const data=useGraph(base.id,documents);
  const [choice,select]=useState('');
  const graph=useMemo(()=>buildGraph(base,documents,data.data?.sources ?? []),[base,documents,data.data]);
  const entities=graph.terms.filter(node=>node.kind==='entity').length;
  const selected=choice!==base.id ? graph.nodes.get(choice) : undefined;
  const related=useMemo(()=>neighbors(graph,selected),[graph,selected]);
  const overview=useMemo(()=>sceneFor(graph),[graph]);
  const scene=useMemo(()=>selected ? sceneFor(graph,selected,related) : overview,[graph,selected,related,overview]);
  const failed=data.data?.failed;
  const go=()=>commitStudioLocation('/knowledge?resource='+base.id);
  if (data.isError) return <StudioQueryError error={message(data.error)} retry={data.refetch} busy={data.isFetching}/>;
  return <div className="kg-board" onKeyDown={e=>{if(e.key==='Escape' && !e.defaultPrevented)select('');}}>
    <header className="kg-toolbar">
      <div className="kg-title">
        <h2 title={base.name}>{base.name}</h2>
        <Button size="icon" variant="ghost" aria-label="打开知识库" title="打开知识库" onClick={go}><ArrowUpRight/></Button>
      </div>
      <div className="kg-counts">
        <span>{documents.length} 份文档</span>
        {!data.isPending && <><span>{entities} 个实体</span><span>{graph.terms.length-entities} 个关键词</span></>}
      </div>
      <NodeSearch graph={graph} focus={select}/>
    </header>
    {!!failed?.size && <div className="kg-warning" role="alert">
      <span title={documents.filter(doc=>failed.has(doc.id)).map(doc=>doc.name).join('、')}>
        {failed.size} 份文档未能载入节点</span>
      <Button size="sm" variant="ghost" disabled={data.isFetching} onClick={()=>void data.refetch()}>重新加载</Button>
    </div>}
    <div className="kg-stage">
      <div className="kg-field">
        <div className="kg-topline">
          <div className="kg-legend" aria-label="图例">
            {Object.entries(names).map(([kind,name])=><span key={kind}><i className={'kg-mark '+kind}/>{name}</span>)}
            {selected && selected.kind!=='document' && <span><i/>同片共现</span>}
          </div>
          {selected && <Button size="sm" onClick={()=>select('')}>全部节点<X/></Button>}
        </div>
        <GraphViewport scene={scene} selected={selected?.id} onPick={select}/>
        <div className="kg-footer">
          {data.isPending ? <span role="status">正在加载图谱…</span>
            : !documents.length ? <span>暂无文档</span>
            : !graph.terms.length ? <span>暂未提取实体或关键词</span>
            : !selected && graph.nodes.size>scene.nodes.length ?
              <span title="搜索可定位未展示的节点">主要节点 {scene.nodes.length} / {graph.nodes.size}</span> :
              <span>{scene.nodes.length} 个节点 · {scene.links.length} 条连线</span>}
          <span>拖动旋转 · 滚轮缩放 · 点击查看</span>
        </div>
      </div>
      {selected && <GraphInspector graph={graph} node={selected} related={related} focus={select}/>}
    </div>
  </div>;
}

function NodeSearch({graph,focus}:{graph:Graph;focus:(id:string)=>void}) {
  const [value,search]=useState('');
  const [open,show]=useState(false);
  const [limit,more]=useState(40);
  const ref=useRef<HTMLInputElement>(null);
  const needle=normalize(value);
  const matches=useMemo(()=>open ? [graph.root,...graph.files,...graph.terms]
    .filter(node=>normalize(node.name).includes(needle)) : [],[graph,needle,open]);
  function choose(id:string) {
    focus(id);
    search('');
    show(false);
    ref.current?.blur();
  }
  return <div className="kg-node-search" onBlur={e=>{if(!e.currentTarget.contains(e.relatedTarget))show(false);}}
    onKeyDown={e=>{
      if(e.key==='Escape') {e.preventDefault(); show(false);ref.current?.blur();}
      if(e.key==='ArrowDown') {e.preventDefault();e.currentTarget.querySelector('button')?.focus();}
    }}>
    <label className="studio-search-field kg-search">
      <Search/><Input ref={ref} value={value} type="search" placeholder="搜索文档、实体或关键词" aria-label="搜索图谱节点"
        onFocus={()=>{show(true);more(40);}}
        onKeyDown={e=>{if(e.key==='Enter' && !e.nativeEvent.isComposing && matches[0])choose(matches[0].id);}}
        onChange={e=>{search(e.target.value);show(true);more(40);}}/>
    </label>
    {open && <div className="kg-options" onKeyDown={e=>{
      if (e.key!=='ArrowDown' && e.key!=='ArrowUp')return;
      e.preventDefault();
      e.stopPropagation();
      const next=e.key==='ArrowDown' ? (e.target as Element).nextElementSibling : (e.target as Element).previousElementSibling;
      (next instanceof HTMLButtonElement ? next : ref.current)?.focus();
    }} onScroll={e=>{
      const div=e.currentTarget;
      if(div.scrollTop+div.clientHeight>=div.scrollHeight-56)more(n=>Math.min(n+40,matches.length));
    }}>
      {matches.slice(0,limit).map(node=><button type="button" key={node.id} onClick={()=>choose(node.id)}>
        <i className={'kg-mark '+node.kind}/><span>{node.name}</span><small>{names[node.kind]}</small>
      </button>)}
      {!matches.length && <p>没有匹配的节点</p>}
    </div>}
  </div>;
}
