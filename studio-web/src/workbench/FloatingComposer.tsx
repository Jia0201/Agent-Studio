import { forwardRef, useLayoutEffect, useRef, type FormEvent, type KeyboardEvent, type ReactNode } from 'react';
import { ArrowUp, Plus, Paperclip, TextQuote } from 'lucide-react';
import { Button, Textarea, Tooltip } from '../workbench-ui/index';

type Props = {
  value: string; busy: boolean; running: boolean; uploading: boolean;
  disabled: boolean; attachmentsAllowed: boolean; readOnly: boolean;
  fileInput: ReactNode; attachmentChips: ReactNode; children?: ReactNode;
  actionLabel?: string; placeholder?: string;
  onChange: (value: string) => void; onUpload: () => void; onSubmit: () => void;
  onTemplate?: () => void;
};

export const FloatingComposer = forwardRef<HTMLTextAreaElement, Props>(({
  value, busy, running, uploading, disabled, attachmentsAllowed, readOnly,
  fileInput, attachmentChips, children, actionLabel = '发送', placeholder = '给模型发送消息',
  onChange, onUpload, onSubmit, onTemplate,
}, forwardedRef) => {
  const localRef = useRef<HTMLTextAreaElement | null>(null);
  const composing = useRef(false);
  useLayoutEffect(() => {
    const node = localRef.current;
    if (!node) return;
    const resize = () => {
      node.style.height = 'auto';
      node.style.height = `${Math.min(Math.max(node.scrollHeight, 44), 180)}px`;
    };
    resize();
    const row = node.parentElement!;
    let width = row.clientWidth, frame = 0;
    const observer = new ResizeObserver(() => {
      if (row.clientWidth !== width) {
        width = row.clientWidth;
        cancelAnimationFrame(frame);
        frame = requestAnimationFrame(resize);
      }
    });
    observer.observe(row);
    return () => { observer.disconnect(); cancelAnimationFrame(frame); };
  }, [value]);
  const setRef = (node: HTMLTextAreaElement | null) => {
    localRef.current = node;
    if (typeof forwardedRef === 'function') forwardedRef(node);
    else if (forwardedRef) forwardedRef.current = node;
  };
  const submit = (event?: FormEvent) => {
    event?.preventDefault();
    if (!disabled && !composing.current) onSubmit();
  };
  const keyDown = (event: KeyboardEvent<HTMLTextAreaElement>) => {
    if (event.key === 'Enter' && !event.shiftKey && !event.nativeEvent.isComposing && !composing.current && event.keyCode !== 229) {
      event.preventDefault();
      submit();
    }
  };
  return <form className="floating-composer-wrap" onSubmit={submit}>
    {children}
    <div className="floating-composer">
      {attachmentChips && <div className="composer-attachments">{attachmentChips}</div>}
      <div className="composer-input-row">
        {fileInput}
        <Textarea ref={setRef} data-testid="chat-input" aria-label="输入内容" value={value} readOnly={readOnly} onChange={event => onChange(event.target.value)} onCompositionStart={() => { composing.current = true; }} onCompositionEnd={() => { composing.current = false; }} onKeyDown={keyDown} placeholder={placeholder} rows={2} />
      </div>
      <div className="composer-footer">
        <div className="composer-tools">
          <Tooltip content={attachmentsAllowed?'添加附件':'当前模型不支持附件'}><span className="composer-control" tabIndex={attachmentsAllowed?undefined:0}><Button className="composer-add" variant="ghost" size="icon" aria-label="添加附件" disabled={readOnly||busy||uploading||!attachmentsAllowed} onClick={onUpload}><Plus/><span className="sr-only"><Paperclip/>添加附件</span></Button></span></Tooltip>
          {onTemplate && <Tooltip content="插入提示词模板"><Button className="composer-tool-btn" variant="ghost" size="sm" aria-label="选择提示词" disabled={readOnly||busy} onClick={onTemplate}><TextQuote/><span>提示词</span></Button></Tooltip>}
        </div>
        <div className="composer-submit-group">
          <span className="composer-inline-hint">{busy ? '正在提交…' : running ? '运行中' : 'Shift + Enter 换行'}</span>
          <Tooltip content={actionLabel}><Button className="composer-send" type="submit" size="icon" variant="default" disabled={disabled} aria-label={actionLabel}><ArrowUp /></Button></Tooltip>
        </div>
      </div>
    </div>
  </form>;
});
FloatingComposer.displayName = 'FloatingComposer';
