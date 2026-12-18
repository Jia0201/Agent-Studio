import { useLayoutEffect, useRef, useState, type ComponentProps } from 'react';
import { CitedAnswer } from '@/features/knowledge/CitedAnswer';

const graphemes = typeof Intl.Segmenter === 'function'
  ? new Intl.Segmenter(undefined,{granularity:'grapheme'})
  : undefined;

/** Reveal only text already received. An appended snapshot, including the final one,
 * extends the visible prefix. Render cards outside this component, intact. */
export function ReplyText({text,citations,live,onReveal}: ComponentProps<typeof CitedAnswer> & {
  live: boolean;
  onReveal: () => void;
}) {
  const animate = live && !!graphemes && typeof window.matchMedia === 'function'
    && !window.matchMedia('(prefers-reduced-motion: reduce)').matches;
  const [shown,setShown] = useState(animate ? '' : text);
  const prefix = useRef(shown);
  useLayoutEffect(()=>{
    if (!animate) {
      prefix.current = text;
      setShown(text);
      return;
    }
    if (!text) return;
    // Corrections replace a stale preview. Never concatenate two different snapshots.
    if (!text.startsWith(prefix.current)) prefix.current = '';
    const segments = graphemes!.segment(text);
    const step = Math.max(1,Math.ceil((text.length - prefix.current.length) / 32));
    let timer: ReturnType<typeof setTimeout>;
    const reveal=()=>{
      const next=segments.containing(prefix.current.length + step - 1);
      prefix.current = next ? text.slice(0,next.index + next.segment.length) : text;
      setShown(prefix.current);
      if (prefix.current.length < text.length) timer=setTimeout(reveal,26);
    };
    reveal();
    return ()=>clearTimeout(timer);
  },[animate,text]);
  useLayoutEffect(()=>{if(animate && shown) onReveal();},[animate,shown,onReveal]);
  return text ? <CitedAnswer text={animate ? shown : text} citations={citations}/> : null;
}
