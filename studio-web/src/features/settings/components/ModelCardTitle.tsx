import { useLayoutEffect, useRef, useState } from 'react';
import * as Tooltip from '@radix-ui/react-tooltip';

function TitleLine({ text, kind }: { text: string; kind: 'name' | 'id' }) {
  const ref = useRef<HTMLSpanElement>(null);
  const [clipped, setClipped] = useState(false);
  useLayoutEffect(() => {
    const line = ref.current!;
    const measure = () => setClipped(line.scrollWidth > line.clientWidth);
    measure();
    const observer = new ResizeObserver(measure);
    observer.observe(line);
    return () => observer.disconnect();
  }, [text]);

  const Line = kind === 'name' ? 'strong' : 'span';
  return (
    <Tooltip.Root>
      <Tooltip.Trigger asChild>
        <Line ref={ref} className={`model-card-${kind}`} tabIndex={clipped ? 0 : undefined}>
          {text}
        </Line>
      </Tooltip.Trigger>
      {clipped && (
        <Tooltip.Portal>
          <Tooltip.Content className="tooltip-content model-card-tooltip" side={kind === 'name' ? 'top' : 'bottom'} sideOffset={6} collisionPadding={12}>
            {text}
          </Tooltip.Content>
        </Tooltip.Portal>
      )}
    </Tooltip.Root>
  );
}

export function ModelCardTitle({ name, model }: { name: string; model: string }) {
  return (
    <div className="model-card-titles">
      <Tooltip.Provider delayDuration={250}>
        <TitleLine kind="name" text={name} />
        <TitleLine kind="id" text={model} />
      </Tooltip.Provider>
    </div>
  );
}
