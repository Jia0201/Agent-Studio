import { useCallback, useRef } from 'react';

/** Keep the latest turn in view as the input or reply grows, unless reading earlier turns. */
export function useConversationScroll() {
  const following = useRef(true);
  const scrollRef = useCallback((node: HTMLDivElement | null) => {
    if (!node) return;
    following.current = true;
    const scrollToEnd = () => {
      if (following.current && node.clientHeight > 0) node.scrollTop = node.scrollHeight;
    };
    const track = () => {
      following.current = node.scrollHeight - node.clientHeight - node.scrollTop < 70;
    };
    node.addEventListener('scroll', track);
    const observer = new ResizeObserver(scrollToEnd);
    observer.observe(node);
    if (node.firstElementChild) observer.observe(node.firstElementChild);
    scrollToEnd();
    return () => {
      observer.disconnect();
      node.removeEventListener('scroll', track);
    };
  }, []);
  return { scrollRef, following };
}
