import { useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import { BookOpen, ChevronRight, FileText, X } from 'lucide-react';
import { api } from '@/shared/api/client';
import { Button, Select } from '@/shared/ui';
import { DirectoryPagination, defaultPageSize } from '@/shared/ui/DirectoryPagination';
import { docPath, locationLabel, message, useScopeKey, type Doc, type Original } from './api';
import { OriginalPreview } from './OriginalPreview';
import { Reader } from './Reader';
import { names, type Graph, type GraphNode } from './graphScene';

type Props = {graph:Graph; node:GraphNode; related:Map<string,number>; focus:(id:string)=>void};
export function GraphInspector(props:Props) {
  return <aside className="kg-inspector" aria-label="节点详情">
    <NodeDetails key={props.node.id} {...props}/>
  </aside>;
}

function NodeDetails({graph,node,related,focus}:Props) {
  const [choice,choose] = useState('');
  const file = node.kind==='document';
  const ids = file ? [node.id] : [...node.occurrences.keys()];
  const id = ids.includes(choice) ? choice : ids[0];
  const doc = graph.docs.get(id)!;
  const list = file ? Array.from({length:doc.chunkCount},(_,i)=>i) : node.occurrences.get(id) ?? [];
  return <>
    <div className="kg-inspector-top">
      <span><i className={'kg-mark '+node.kind}/>{names[node.kind]}</span>
      <Button size="icon" variant="ghost" aria-label="关闭节点详情" onClick={()=>focus(graph.root.id)}><X/></Button>
    </div>
    <h3>{node.name}</h3>
    <p>{file ? doc.chunkCount+' 个切片' : node.occurrences.size+' 份文档 · '+node.count+' 个切片'}</p>
    {!!related.size && <section>
      <h4>{file?'文档内的词':'同片共现'} <small>{related.size}</small></h4>
      <div className="kg-relations">
        {[...related].slice(0,10).map(([key,total])=>{
          const item=graph.nodes.get(key)!;
          return <button type="button" key={key} title={item.name+' · '+total+' 个切片'} onClick={()=>focus(key)}>
            <i className={'kg-mark '+item.kind}/><span>{item.name}</span><small>{total}</small>
          </button>;
        })}
      </div>
    </section>}
    <section className="kg-sources">
      <h4>来源切片 <small>{list.length}</small></h4>
      {!file && (ids.length>1 ? <Select value={id} onValueChange={choose} aria-label="来源文档">
        {ids.map(id=><option value={id} key={id}>{graph.docs.get(id)!.name}</option>)}
      </Select> : <button type="button" className="kg-file-link" onClick={()=>focus(id)}>
        <FileText/><span>{doc.name}</span><ChevronRight/>
      </button>)}
      <Sources key={id} base={graph.root.id} doc={doc} indexes={list}/>
    </section>
  </>;
}

// Text is requested only after selecting a node. Check both revisions before
// pairing a passage with a graph reference, including after a background rebuild.
function Sources({base,doc,indexes}:{base:string;doc:Doc;indexes:number[]}) {
  const [page,setPage]=useState(1);
  const [size,setSize]=useState(defaultPageSize);
  const [active,open]=useState<number>();
  const [original,preview]=useState(false);
  const target={baseId:base,documentId:doc.id,revision:doc.revision,name:doc.name};
  const result=useQuery({
    queryKey:[...useScopeKey(),'document',base,doc.id,doc.revision,doc.chunkRevision],
    queryFn:({signal})=>api<Original>(docPath(base,doc.id),{signal}),
    retry:false, gcTime:0, refetchOnWindowFocus:false,
  });
  const data=result.data;
  if (result.isPending) return <p role="status">正在读取切片…</p>;
  if (result.isError || !data || data.document.id!==doc.id || data.document.revision!==doc.revision ||
    (doc.chunkRevision && data.document.chunkRevision!==doc.chunkRevision)) return <div role="alert">
    {result.isError?message(result.error):'文档已更新，请重新加载。'}
    <Button size="sm" variant="ghost" onClick={()=>void result.refetch()}>重新加载</Button>
  </div>;
  const start=(page-1)*size;
  const rows=indexes.slice(start,start+size);
  const byIndex=new Map(data.chunks.map(chunk=>[chunk.index,chunk]));
  return <>
    <div className="kg-chunk-list" key={page+'-'+size}>
      {rows.map(index=>{
        const chunk=byIndex.get(index);
        if (!chunk) return null;
        return <button type="button" key={index} onClick={()=>open(index)} aria-label={'查看切片 #'+(index+1)}>
          <strong>切片 #{index+1}<small>{locationLabel(chunk,doc.name)}</small><ChevronRight/></strong>
          <span>{chunk.text || chunk.caption}</span>
        </button>;
      })}
    </div>
    {indexes.length>defaultPageSize && <DirectoryPagination label="来源切片" page={page} total={indexes.length}
      pageSize={size} onPage={setPage} onPageSize={value=>{setSize(value);setPage(1);}}/>}
    <Button onClick={()=>preview(true)}><BookOpen/>查看原文</Button>
    {original && <OriginalPreview target={{...target,page:byIndex.get(rows[0])?.page}} onClose={()=>preview(false)}/>}
    {active!==undefined && <Reader target={{...target,index:active}} chunkRevision={doc.chunkRevision} onClose={()=>open(undefined)}/>}
  </>;
}
