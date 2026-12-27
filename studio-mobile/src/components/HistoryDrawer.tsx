import {useId, useLayoutEffect, useRef, type ReactNode} from 'react';
import './history-drawer.css';

type Props = {open: boolean; onOpenChange: (open: boolean) => void; children: ReactNode};

export function HistoryDrawer({open, onOpenChange, children}: Props) {
  const id = useId();
  const button = useRef<HTMLButtonElement>(null);
  const dialog = useRef<HTMLDialogElement>(null);
  useLayoutEffect(() => {
    const modal = dialog.current;
    const trigger = button.current;
    if (!open || !modal) return;
    modal.showModal();
    return () => {
      modal.close();
      trigger?.focus({preventScroll:true});
    };
  }, [open]);

  return <>
    <button ref={button} type="button" className="icon-button" aria-label="历史会话"
      aria-haspopup="dialog" aria-controls={id} aria-expanded={open} onClick={() => onOpenChange(true)}>◷</button>
    <dialog id={id} ref={dialog} className="history-overlay" aria-labelledby={id + '-heading'}
      onCancel={event => {event.preventDefault(); onOpenChange(false);}}
      onClick={event => {if (event.target === event.currentTarget) onOpenChange(false);}}>
      <section className="history">
        <header>
          <h2 id={id + '-heading'}>历史会话</h2>
          <button type="button" className="icon-button" aria-label="关闭历史" onClick={() => onOpenChange(false)}>×</button>
        </header>
        <div className="history-list">{children}</div>
      </section>
    </dialog>
  </>;
}
