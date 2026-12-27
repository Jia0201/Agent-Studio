import { useEffect, useRef, useState, type ReactNode } from 'react';
import { ImageOff, LoaderCircle, RefreshCw, X } from 'lucide-react';
import { Button, Dialog, DialogClose, DialogContent, DialogTitle, DialogTrigger } from '@/shared/ui';
import { useAttachmentImage } from '../useAttachmentImage';

export function AttachmentImage({ id, label, compact = false }: { id: string; label: string; compact?: boolean }) {
  const { src, loading, message, retry, onError } = useAttachmentImage(id);
  const className = compact ? 'attachment-thumb' : 'message-image';
  if (loading) {
    return <span className={className} role="status" aria-busy="true" aria-label={`正在加载${label}`}><LoaderCircle className="spin" /></span>;
  }
  if (message) {
    if (retry) return (
      <button type="button" className={`${className} image-retry`} aria-label={`重试加载${label}`}
        title="重新加载图片" onClick={retry}>
        <RefreshCw />{!compact && message}
      </button>
    );
    return (
      <span className={className} role="img" aria-label={`${label} ${message}`} title={message}>
        <ImageOff />{!compact && message}
      </span>
    );
  }
  if (compact) return <img className={className} alt="" src={src} onError={onError} />;
  return (
    <Dialog>
      <DialogTrigger className="message-image" aria-label={`预览${label}`}>
        <img src={src} alt={label} onError={onError} />
      </DialogTrigger>
      <DialogContent className="playground-image-preview" aria-describedby={undefined}>
        <DialogTitle className="sr-only">{label}</DialogTitle>
        <DialogClose asChild>
          <Button size="icon" aria-label="关闭预览"><X /></Button>
        </DialogClose>
        <img src={src} alt={label} onError={onError} />
      </DialogContent>
    </Dialog>
  );
}

function MessageImages({ ids }: { ids: string[] }) {
  const row = useRef<HTMLDivElement>(null);
  const [visible, setVisible] = useState(typeof IntersectionObserver === 'undefined');
  useEffect(() => {
    if (!row.current || visible) return;
    const observer = new IntersectionObserver(entries => {
      if (entries.some(entry => entry.isIntersecting)) setVisible(true);
    }, { rootMargin: '240px' });
    observer.observe(row.current);
    return () => observer.disconnect();
  }, [visible]);

  return (
    <div className="message-images" ref={row}>
      {ids.map((id, index) => visible
        ? <AttachmentImage key={id} id={id} label={`图片 ${index + 1}`} />
        : <span key={id} className="message-image" aria-hidden="true" />)}
    </div>
  );
}

export function UserMessage({ attachments, children }: { attachments?: string[]; children: ReactNode }) {
  return (
    <div className="user-line">
      {!!attachments?.length && <MessageImages ids={attachments} />}
      <div className="user-message">{children}</div>
    </div>
  );
}
