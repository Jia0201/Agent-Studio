import {useLayoutEffect, useRef, useState} from 'react';

const graphemes = typeof Intl.Segmenter === 'function'
  ? new Intl.Segmenter(undefined, {granularity:'grapheme'}) : undefined;
const characterMs = 20;
const maxPaints = 40;

/** Only pace appended prose. Card payloads and corrections must reach the renderer intact. */
export function revealReply(prefix: string, text: string, show: (value: string) => void, notBefore = 0) {
  if (prefix === text) return;
  if (!text.startsWith(prefix) || /```(?:a2ui|json)|^\s*[\[{]/i.test(text) ||
      !graphemes || typeof requestAnimationFrame !== 'function' || document.hidden ||
      globalThis.matchMedia?.('(prefers-reduced-motion: reduce)').matches) {
    show(text);
    return;
  }

  // Locate only the next visible boundary, even for a large replay after reconnecting.
  const pending = text.slice(prefix.length);
  const segments = graphemes.segment(pending);
  const receivedAt = performance.now();
  const start = Math.max(receivedAt, notBefore);
  const stride = Math.max(1, (pending.length - 1) / (maxPaints - 1));
  let lastPaint = start;
  let offset = 0;
  let step = -1;
  let frame: number | undefined;
  function reveal(now: number) {
    if (document.hidden || now - lastPaint > characterMs * maxPaints) {
      show(text);
      return;
    }
    // Limit each paint to one step, even if the browser missed several frames.
    if (now - start >= (step + 1) * characterMs) {
      lastPaint = now;
      step++;
      const next = segments.containing(Math.max(offset, Math.round(step * stride)));
      offset = next ? next.index + next.segment.length : pending.length;
      show(text.slice(0, prefix.length + offset));
    }
    if (offset < pending.length) frame = requestAnimationFrame(reveal);
  }
  reveal(receivedAt);
  return () => { if (frame !== undefined) cancelAnimationFrame(frame); };
}

export function useReplyText(text: string, animate: boolean) {
  const [shown, setShown] = useState(animate ? '' : text);
  const progress = useRef({prefix:shown, nextPaint:0});
  useLayoutEffect(() => {
    function show(value: string) {
      // Several deltas and the final state can arrive before a single browser paint.
      progress.current = {prefix:value, nextPaint:animate ? performance.now() + characterMs : 0};
      setShown(value);
    }
    if (!animate) {
      show(text);
      return;
    }
    const {prefix, nextPaint} = progress.current;
    return revealReply(prefix, text, show, nextPaint);
  }, [animate, text]);
  return animate ? shown : text;
}
