import { useLayoutEffect, useRef, useState } from 'react';
import { isActive, type RunView } from '@agent-studio/contracts/legacy/index';
import { MarkdownMessage } from '@/shared/ui';

const graphemes = typeof Intl.Segmenter === 'function'
  ? new Intl.Segmenter(undefined, { granularity: 'grapheme' })
  : undefined;
const CHARACTER_MS = 24;
const MAX_CATCH_UP_MS = 1600;

/** Keep this mounted through the empty first snapshot and the final response of one attempt. */
export function ChatReply({ run }: { run: RunView }) {
  const { text, status } = run;
  const [startedLive] = useState(() => run.snapshot.operation === 'chat' && isActive(status));
  const animate = startedLive && status !== 'cancel_requested' && (isActive(status) || status === 'succeeded');
  const [shown, setShown] = useState('');
  const prefix = useRef('');

  useLayoutEffect(() => {
    if (!animate || prefix.current === text) return;
    const show = (value: string) => {
      prefix.current = value;
      setShown(value);
    };
    // Snapshots are authoritative. Never append a correction to stale text.
    if (!text.startsWith(prefix.current) || !graphemes || document.hidden ||
        document.documentElement.dataset.studioMotion === 'off' ||
        typeof requestAnimationFrame !== 'function' || typeof window.matchMedia !== 'function' ||
        window.matchMedia('(prefers-reduced-motion: reduce)').matches) {
      show(text);
      return;
    }

    const start = prefix.current.length;
    const tail = text.slice(start);
    const segments = graphemes.segment(tail);
    const interval = Math.min(CHARACTER_MS, MAX_CATCH_UP_MS / tail.length);
    let nextAt = performance.now();
    let offset = 0;
    let frame: number | undefined;
    function reveal(now: number) {
      if (document.hidden) return show(text);
      if (now >= nextAt) {
        // Catch up after slow frames without splitting emoji or combining characters.
        const skipped = Math.floor((now - nextAt) / interval);
        const next = segments.containing(offset + skipped);
        if (!next) return show(text);
        offset = next.index + next.segment.length;
        if (offset >= tail.length) return show(text);
        show(text.slice(0, start + offset));
        nextAt += (skipped + 1) * interval;
      }
      frame = requestAnimationFrame(reveal);
    }
    reveal(nextAt);
    return () => { if (frame !== undefined) cancelAnimationFrame(frame); };
  }, [animate, text]);

  return text ? <MarkdownMessage text={animate ? shown : text} /> : null;
}
