import type { ReactNode } from 'react';
import { Search } from 'lucide-react';
import { Input } from '@/shared/ui';
import { DirectoryPagination } from '@/shared/ui/DirectoryPagination';
import { useRows } from './useEvaluationDirectory';

type TableProps<T> = {
  label:string;fields:[string,(row:T)=>ReactNode][];identify:(row:T)=>string;
  tools?:ReactNode;empty?:string;
};

export function EvaluationTable<T>({rows,match,...props}:TableProps<T> & {rows:T[];match:(row:T)=>string}) {
  const directory = useRows(rows,match);
  return <EvaluationRows {...props} directory={directory}/>;
}

export function EvaluationRows<T>({label,fields,identify,tools,empty,directory}:TableProps<T> & {
  directory:ReturnType<typeof useRows<T>>;
}) {
  const {items,term,search,paging} = directory;
  return <section className="ev-grid" aria-label={label}>
    <div className="ev-grid-tools">
      <label className="ev-search"><Search aria-hidden="true"/>
        <Input aria-label={'搜索'+label} placeholder={'搜索'+label} value={term} onChange={e=>search(e.target.value)}/>
      </label>
      {tools}
    </div>
    <div className="ev-grid-scroll" key={paging.page+'-'+paging.pageSize+'-'+term}>
      {items.length ? <table aria-label={label}>
        <thead><tr>{fields.map(([title])=><th scope="col" key={title}>{title}</th>)}</tr></thead>
        <tbody>{items.map(row=><tr key={identify(row)}>
          {fields.map(([title,value])=><td key={title}>{value(row) ?? '—'}</td>)}
        </tr>)}</tbody>
      </table> : <p className="ev-blank">{term ? '没有匹配的记录' : empty ?? '暂无'+label}</p>}
    </div>
    <DirectoryPagination {...paging} label={label}/>
  </section>;
}
