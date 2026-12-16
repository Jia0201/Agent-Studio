import { memo, useState } from 'react';
import { FileText } from 'lucide-react';
import { MarkdownMessage } from '@/shared/ui/MarkdownMessage';
import { locationLabel, validId, type Citation } from './api';
import { Reader } from './Reader';

type Props = {text: string; citations?: Citation[]; disableLinks?: boolean};

export const CitedAnswer = memo(function CitedAnswer({text, citations, disableLinks}: Props) {
  const [selected, setSelected] = useState<number>();
  if (!Array.isArray(citations) || !citations.length)
    return <MarkdownMessage text={text} disableLinks={disableLinks}/>;

  // Only the current run can supply source IDs. Unmatched model markers remain plain text.
  const numbers = new Set(Array.from(text.matchAll(/\[([1-9]\d{0,9})\]/g), match => Number(match[1])));
  const sources = citations.filter(c => c && numbers.has(c.number) && validId(c.baseId) && validId(c.documentId) &&
    /^[1-9]\d{0,18}$/.test(c.revision) && typeof c.name === 'string' &&
    Number.isInteger(c.chunk?.index) && c.chunk.index >= 0 && c.chunk.index < 2048 &&
    citations.filter(item => item?.number === c.number).length === 1);
  if (!sources.length) return <MarkdownMessage text={text} disableLinks={disableLinks}/>;
  const active = sources.find(c => c.number === selected);
  return <>
    <MarkdownMessage text={text} disableLinks={disableLinks} renderReference={number => {
      const source = sources.find(c => c.number === number);
      return source && <button type="button" className="kb-inline" title={source.name + ' · ' + locationLabel(source.chunk)}
        aria-label={'查看引用 ' + number} onClick={() => setSelected(number)}>[{number}]</button>;
    }}/>
    <div className="kb-citations" aria-label="引用来源">
      {sources.map(c => <button key={c.number} type="button" onClick={() => setSelected(c.number)}>
        <FileText size={14}/><span>[{c.number}] {c.name} · {locationLabel(c.chunk)}</span>
      </button>)}
    </div>
    {active && <Reader key={active.documentId + ':' + active.chunk.index}
      target={{...active, index:active.chunk.index}} onClose={() => setSelected(undefined)}/>}
  </>;
});
