import { useLayoutEffect, useRef, useState, type ReactNode } from 'react';

const graphemes = typeof Intl.Segmenter === 'function'
  ? new Intl.Segmenter(undefined, {granularity: 'grapheme'})
  : undefined;
const CHARACTER_MS = 19;
const MAX_CATCH_UP_MS = 420;

/** This component stays mounted from the first preview through the committed turn. */
export function BuilderReply({text = '', streaming, onReveal, children}: {
  text?: string; streaming: boolean; onReveal: () => void; children?: ReactNode;
}) {
  const [startedHere] = useState(streaming);
  const [shown, setShown] = useState(streaming ? '' : text);
  const prefix = useRef(shown);
  const paragraph = useRef<HTMLParagraphElement>(null);

  useLayoutEffect(() => {
    if (!startedHere || text === prefix.current) return;
    function show(value: string) {
      prefix.current = value;
      setShown(value);
    }
    // Corrections replace the preview immediately. Never append to a stale prefix.
    if (!text.startsWith(prefix.current) || !graphemes || document.hidden || typeof requestAnimationFrame !== 'function' ||
        typeof window.matchMedia !== 'function' || window.matchMedia('(prefers-reduced-motion: reduce)').matches ||
        paragraph.current?.closest('.studio-reduced-motion')) {
      show(text);
      return;
    }

    const ends: number[] = [];
    const segments = graphemes.segment(text);
    let offset = prefix.current.length;
    while (offset < text.length) {
      const next = segments.containing(offset);
      if (!next) return show(text);
      offset = next.index + next.segment.length;
      ends.push(offset);
    }
    // Use elapsed time, so long chunks and missed frames cannot build up a playback queue.
    const start = performance.now();
    const interval = Math.min(CHARACTER_MS, MAX_CATCH_UP_MS / ends.length);
    let frame: number | undefined;
    function reveal(now: number) {
      // Keep the first grapheme visible for one normal character interval, even for a long final frame.
      const elapsed = now - start;
      const index = elapsed < CHARACTER_MS ? 0 : Math.floor(elapsed / interval);
      if (index >= ends.length - 1 || document.hidden) {
        show(text);
        return;
      }
      show(text.slice(0, ends[index]));
      frame = requestAnimationFrame(reveal);
    }
    reveal(start);
    return () => { if (frame !== undefined) cancelAnimationFrame(frame); };
  }, [startedHere, text]);

  useLayoutEffect(() => {
    if (startedHere && shown) onReveal();
  }, [startedHere, shown, onReveal]);

  if (!text) return null;
  const revealing = streaming || (startedHere && shown !== text);
  if (!revealing && children) return children;
  return <p ref={paragraph} className={revealing ? 'ab-reply-stream' : undefined}
    aria-busy={revealing || undefined}>{startedHere ? shown : text}</p>;
}
