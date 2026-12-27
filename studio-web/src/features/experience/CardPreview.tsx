import { useEffect, useLayoutEffect, useMemo, useRef, useState, type ReactNode } from 'react';
import { Monitor, MousePointer2, Smartphone } from 'lucide-react';
import {
  A2UI_DEMO_PRESETS, parseA2uiMessages, type A2uiWorkspaceSettings,
} from '@agent-studio/contracts/a2ui';
import { ErrorMessage } from '@/shared/ui';
import { A2uiSurfaceBlock } from '@/shared/ui/A2uiMessage';
import { cardDesign, draftPreview } from './cardDraft';
import { useCardImage } from './CardReference';

// Measure the unscaled surface so fitting never changes line breaks or the saved card.
function FittedCard({ children, hidden }: { children: ReactNode; hidden: boolean }) {
  const frame = useRef<HTMLDivElement>(null);
  useLayoutEffect(() => {
    const box = frame.current;
    const stage = box?.parentElement;
    const content = box?.firstElementChild;
    if (hidden || !box || !stage || !(content instanceof HTMLElement) || typeof ResizeObserver === 'undefined') return;
    const fit = () => {
      const height = content.offsetHeight;
      if (!height || !stage.clientHeight) return;
      // Keep long cards readable and let the canvas scroll once the minimum is reached.
      const scale = Math.max(0.7, Math.min(1, (stage.clientHeight - 32) / height));
      content.style.transform = scale < 1 ? 'scale(' + scale + ')' : '';
      box.style.height = scale < 1 ? Math.ceil(height * scale) + 'px' : '';
    };
    const observer = new ResizeObserver(fit);
    observer.observe(stage);
    observer.observe(content);
    fit();
    return () => observer.disconnect();
  }, [hidden]);
  return <div ref={frame} className="cd-fit" hidden={hidden}><div>{children}</div></div>;
}

export function CardPreview({ preview, theme, generating, locked, onPick, images, focus }: {
  preview: ReturnType<typeof draftPreview>;
  theme: A2uiWorkspaceSettings;
  generating: boolean;
  locked: boolean;
  onPick: (id: string) => void;
  images: File[];
  focus?: {file: File};
}) {
  const [narrow, setNarrow] = useState(false);
  const [picking, setPicking] = useState(false);
  const [comparison, setComparison] = useState<File>();
  const [index, setIndex] = useState(0);
  const image = images[index] ?? images[0];
  const referenceUrl = useCardImage(comparison ?? image);
  const comparing = !!comparison;
  const { messages, error, design, needsLayout } = preview;
  const showImage = referenceUrl && (!messages.length || comparing);
  useEffect(() => { setComparison(undefined); setPicking(false); setIndex(0); }, [images[0], preview.content]);
  useEffect(() => { if (focus) { setComparison(focus.file); setPicking(false); } }, [focus]);
  const example = useMemo(() => {
    if (messages.length || error) return;
    const preset = A2UI_DEMO_PRESETS.find(p =>
      design.visual && cardDesign(parseA2uiMessages(p.jsonl)).visual === design.visual
    ) ?? A2UI_DEMO_PRESETS[design.layout === 'metrics' ? 2 : 0];
    const overrides = Object.fromEntries(Object.entries(design).filter(([, value]) => value !== undefined));
    return draftPreview(preset.jsonl, overrides, theme.allowedComponents);
  }, [messages, error, design, theme.allowedComponents]);
  return (
    <section className="cd-preview" aria-label="实时预览">
      <header className="cd-panel-head">
        <strong>{showImage ? 'UI 参考图' : example ? '样式示例' : '实时预览'}</strong>
        {showImage && images.length > 1 && <button type="button" className="cd-style-pick"
          onClick={() => {
            const next = (images.indexOf(comparison ?? image) + 1) % images.length;
            setIndex(next);
            if (comparing) setComparison(images[next]);
          }}>下一张</button>}
        {(image || comparison) && (messages.length > 0 || comparing) && <button className="cd-style-pick" type="button" aria-pressed={comparing}
          onClick={() => { setComparison(comparing ? undefined : image); setPicking(false); }}>
          {comparing ? '返回卡片' : '对照原图'}
        </button>}
        {!showImage && messages.filter(m => m.createSurface).length === 1 && !error && <button className="cd-style-pick" type="button" disabled={locked}
          aria-label={picking ? '取消点选' : '点选改样式'} title={picking ? '取消点选' : '点选改样式'} aria-pressed={picking} onClick={() => setPicking(!picking)}>
          <MousePointer2 /><span>{picking ? '取消点选' : '点选改样式'}</span>
        </button>}
        <div className="cd-view-toggle">
          <button type="button" aria-label="宽屏预览" aria-pressed={!narrow} onClick={() => setNarrow(false)}><Monitor /><span>宽屏</span></button>
          <button type="button" aria-label="窄屏预览" aria-pressed={narrow} onClick={() => setNarrow(true)}><Smartphone /><span>窄屏</span></button>
        </div>
      </header>
      <div className="cd-stage" data-narrow={narrow}>
        {generating && <span role="status" className="cd-generating">助手正在设计卡片…</span>}
        {showImage && <img className="cd-reference-image" alt="卡片设计参考图" src={referenceUrl} />}
        {error ? <ErrorMessage message={error} /> : <FittedCard hidden={!!showImage}>
          {messages.length ? <div className="cd-surface" data-picking={picking}
            onPointerDownCapture={event => { if (picking) event.preventDefault(); }}
            onClickCapture={event => {
              if (!picking) return;
              event.preventDefault();
              event.stopPropagation();
              if (!(event.target instanceof Element) || locked) return;
              const host = event.target.closest('a2ui-basic-button') ?? event.target.closest('[data-studio-component-id]');
              const id = host?.getAttribute('data-studio-component-id');
              if (id) { setPicking(false); onPick(id); }
            }}>
            <A2uiSurfaceBlock messages={messages} themeSettings={theme} />
            {needsLayout && <p>当前预览保留原有结构，生成后会应用新布局。</p>}
          </div> : example && !example.blocked ? (
            <div inert className="cd-sample-card">
              <A2uiSurfaceBlock themeSettings={theme} messages={example.messages} />
            </div>
          ) : <strong>描述你想要的卡片</strong>}
        </FittedCard>}
      </div>
    </section>
  );
}
