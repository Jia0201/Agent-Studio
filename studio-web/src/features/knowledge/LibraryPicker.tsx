import { useState } from 'react';
import { Check, ChevronRight, Search, X } from 'lucide-react';
import { Button, Dialog, DialogContent, DialogTitle, Input, StudioQueryError } from '@/shared/ui';
import { DirectoryPagination, defaultPageSize } from '@/shared/ui/DirectoryPagination';
import { BookIcon, DocumentIcon } from './KnowledgeItems';
import { trialSettings, type Trial } from './RetrievalTrial';
import { message, useDetail, type Base } from './api';
import './library-picker.css';

// A missing key excludes a library. A key without a range includes the entire library.
export type LibraryRanges = Map<string, Trial['range']>;
type Props = {
  items:Base[]; selected:string[]; drafts:Record<string,Trial>;
  close:()=>void; save:(ids:string[], ranges:LibraryRanges)=>void;
};

function usePage<T>(items:T[], label:string, name:(item:T)=>string, start=0) {
  const [search,setSearch] = useState('');
  const [size,setSize] = useState(defaultPageSize);
  const [current,setCurrent] = useState(Math.floor(Math.max(start,0)/defaultPageSize)+1);
  const query = search.trim().toLowerCase();
  const filtered = query ? items.filter(item => name(item).toLowerCase().includes(query)) : items;
  const page = Math.min(current,Math.max(1,Math.ceil(filtered.length/size)));
  return {
    rows:filtered.slice((page-1)*size,page*size), listKey:[query,page,size].join(':'),
    search:<label className="studio-search-field"><Search/>
      <Input type="search" aria-label={'搜索'+label} placeholder={label === '知识库' ? '搜索名称或知识库 ID' : '搜索文档或目录'}
        value={search} onChange={e => {setSearch(e.target.value);setCurrent(1);}}/>
    </label>,
    pagination:<DirectoryPagination label={label} page={page} pageSize={size} total={filtered.length}
      onPage={setCurrent} onPageSize={value => {setSize(value);setCurrent(1);}}/>,
  };
}

export function LibraryPicker({items,selected,drafts,close,save}:Props) {
  const [chosen,setChosen] = useState<LibraryRanges>(() => new Map(selected.map(id => [id,drafts[id]?.range])));
  const [focused,setFocused] = useState(selected[0]);
  const page = usePage(items,'知识库',b => b.name+' '+(b.knowledgeId || b.id),items.findIndex(b => b.id === focused));
  const current = page.rows.find(b => b.id === focused) ?? page.rows[0];
  const visible = new Set(items.map(b => b.id));
  const valid = [...chosen.keys()].filter(id => visible.has(id));
  function update(id:string, include:boolean, range?:Trial['range']) {
    setFocused(id);
    setChosen(previous => {
      const next = new Map(previous);
      if (include) next.set(id,range);
      else next.delete(id);
      return next;
    });
  }
  return <Dialog open onOpenChange={open => {if (!open) close();}}>
    <DialogContent className="kb-modal kb-picker" aria-describedby={undefined}>
      <header><DialogTitle>选择知识库</DialogTitle>
        <Button size="icon" variant="ghost" aria-label="关闭" onClick={close}><X/></Button>
      </header>
      <div className="kb-picker-columns">
        <section aria-label="知识库列表">
          <header><h3>知识库</h3><small>{items.length}</small></header>
          {page.search}
          <div className="kb-pick-list" key={page.listKey}>
            {page.rows.map(b => {
              const range = chosen.get(b.id);
              const identifier = b.knowledgeId || b.id;
              return <div key={b.id} className="kb-pick-row" data-current={current?.id===b.id}>
                <input type="checkbox" aria-label={'选择整库 '+b.name} checked={chosen.has(b.id) && !range}
                  ref={node => {if (node) node.indeterminate = !!range;}}
                  onChange={e => update(b.id,e.target.checked)}/>
                <button type="button" aria-label={'查看文档 '+b.name} aria-pressed={current?.id===b.id}
                  onClick={() => setFocused(b.id)}>
                  <BookIcon id={b.id}/>
                  <span><strong title={b.name}>{b.name}</strong><small title={identifier}>{identifier}</small></span>
                  <small>{range ? range.documentIds.length ? '已选 '+range.documentIds.length+' 份' : '指定目录'
                    : b.documentCount+' 份'}</small>
                  <ChevronRight/>
                </button>
              </div>;
            })}
            {!page.rows.length && <p>没有匹配的知识库</p>}
          </div>
          {page.pagination}
        </section>
        {current ? <DocumentPicker key={current.id} base={current} included={chosen.has(current.id)}
          range={chosen.get(current.id)} update={(include,range) => update(current.id,include,range)}/>
          : <section className="kb-pick-blank"><p>请先选择知识库</p></section>}
      </div>
      <footer>
        <small aria-live="polite">已选 {valid.length} 个知识库</small>
        <Button onClick={close}>取消</Button>
        <Button variant="default" disabled={!valid.length && !selected.length} onClick={() => save(valid,chosen)}>确定</Button>
      </footer>
    </DialogContent>
  </Dialog>;
}

function DocumentPicker({base,included,range,update}:{
  base:Base; included:boolean; range:Trial['range']; update:(include:boolean, range?:Trial['range'])=>void;
}) {
  const detail = useDetail(base.id);
  const loaded = detail.isSuccess && detail.data.base.id === base.id;
  const available = loaded ? trialSettings(detail.data,{range}).available : [];
  const docs = usePage(available,'文档',doc => doc.folder+'/'+doc.name);
  const {folder,documentIds} = range ?? {folder:'',documentIds:[]};
  const atLimit = documentIds.length >= 256;
  const stale = loaded && ((!!folder && !available.length) || documentIds.some(id => !available.some(doc => doc.id===id)));
  function toggle(id:string,checked:boolean) {
    const next = checked ? [...documentIds,id] : documentIds.filter(value => value!==id);
    update(!!next.length || !!folder,{folder,documentIds:next});
  }
  return <section aria-label="文档列表">
    <header>
      <h3 title={base.name}>文档 · {base.name}</h3>
      {!!documentIds.length && <small>已选 {documentIds.length} 份</small>}
      <Button variant="ghost" size="sm" aria-pressed={included && !range}
        onClick={() => update(!included || !!range)}>{included && !range && <Check/>}全部文档</Button>
    </header>
    {docs.search}
    {folder && <div className="kb-pick-folder"><small title={folder}>目录 · {folder}</small>
      <Button size="sm" variant="ghost" onClick={() => update(true,documentIds.length ? {folder:'',documentIds} : undefined)}>清除目录</Button>
    </div>}
    {(atLimit || stale) && <small role="alert">{stale ? '检索范围已失效，请重新选择。' : '最多指定 256 份文档。'}</small>}
    <div className="kb-pick-list kb-pick-documents" key={docs.listKey}>
      {detail.isError ? <StudioQueryError error={message(detail.error)} busy={detail.isFetching} retry={() => void detail.refetch()}/>
        : !loaded ? <p role="status">正在读取文档…</p>
        : !docs.rows.length ? <p>{available.length ? '没有匹配的文档' : '暂无文档'}</p>
        : docs.rows.map(doc => {
          const checked = documentIds.includes(doc.id);
          return <label key={doc.id} className="kb-pick-row" data-checked={checked}>
            <input type="checkbox" aria-label={'选择文档 '+doc.name} checked={checked} disabled={atLimit && !checked}
              onChange={e => toggle(doc.id,e.target.checked)}/>
            <DocumentIcon name={doc.name}/>
            <span><strong title={doc.name}>{doc.name}</strong>{doc.folder && <small title={doc.folder}>{doc.folder}</small>}</span>
            <small>{doc.chunkCount} 个切片</small>
          </label>;
        })}
    </div>
    {loaded && docs.pagination}
  </section>;
}
