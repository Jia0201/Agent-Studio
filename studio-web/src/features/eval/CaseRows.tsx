import { useState } from 'react';
import { Button } from '@/shared/ui';
import { DirectoryPagination,defaultPageSize } from '@/shared/ui/DirectoryPagination';

export function useCasePage(length:number,label:string) {
  const [page,setPage] = useState(1);
  const [size,setSize] = useState(defaultPageSize);
  const current = Math.min(page,Math.max(1,Math.ceil(length/size)));
  const start = (current-1)*size;
  return {start,end:start+size,show:(index:number)=>setPage(1+Math.floor(index/size)),
    controls:length>defaultPageSize && <DirectoryPagination label={label} total={length} page={current} pageSize={size}
      onPage={setPage} onPageSize={s=>{setSize(s);setPage(1);}}/>};
}

export function PasteCases({disabled,append,maxColumns=3,columns='用户输入、预期结果、前序问题（可选，多轮用 | 分隔）'}:{
  disabled:boolean;append:(rows:string[][])=>void;columns?:string;maxColumns?:2|3;
}) {
  const [text,setText] = useState('');
  const [error,setError] = useState('');
  return <details className="ev-paste">
    <summary>从表格批量粘贴</summary>
    <label>每行一条，按 Tab 分列。列顺序为{columns}
      <textarea rows={4} aria-label="粘贴用例" value={text} disabled={disabled}
        onChange={event=>{setError('');setText(event.target.value);}}/>
    </label>
    {error && <p role="alert">{error}</p>}
    <Button size="sm" disabled={disabled || !text.trim()} onClick={()=>{
      const rows = text.split(/\r?\n/).filter(row=>row.trim()).map(row=>row.split('\t').map(v=>v.trim()));
      const invalid = rows.findIndex(row=>!row[0] || !row[1] || row.length>maxColumns);
      if(invalid>=0) return setError('请检查第 '+(invalid+1)+' 行的列数和必填内容。');
      append(rows);setText('');
    }}>加入评测集</Button>
  </details>;
}
