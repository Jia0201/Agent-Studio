import { useEffect, useState } from 'react';
import { Check, Copy } from 'lucide-react';
import { Tooltip } from '@/shared/ui';

export function Identifier({id,label='知识库 ID'}:{id:string;label?:string}) {
  const [state, setState] = useState<'copied'|'manual'>();
  useEffect(() => {
    if (state !== 'copied') return;
    const timer = window.setTimeout(() => setState(undefined), 1800);
    return () => window.clearTimeout(timer);
  },[state]);
  return <div className="kb-identifier">
    <span>{label}</span>
    {state === 'manual' ? <input aria-label={label} readOnly autoFocus value={id} onFocus={e => e.target.select()}/> :
      <Tooltip content={id}><code tabIndex={0}>{id}</code></Tooltip>}
    <Tooltip content={state === 'manual' ? '请选择并手动复制' : '复制' + label}>
      <button type="button" aria-label={'复制' + label} onClick={async () => {
        try {await navigator.clipboard.writeText(id); setState('copied');}
        catch {setState('manual');}
      }}>
        {state === 'copied' ? <Check/> : <Copy/>}<span aria-live="polite">{state === 'copied' ? '已复制' : state === 'manual' ? '手动复制' : '复制'}</span>
      </button>
    </Tooltip>
  </div>;
}
