import { useLayoutEffect, useRef, useState, type ReactNode } from 'react';
import { ArrowUp, FileInput, Hand, Paperclip, ShieldCheck, Zap } from 'lucide-react';
import { SessionFileNotice, SessionFilePicker, type SessionFileDraft } from '@/shared/ui/SessionFiles';
import { Tooltip } from '@/shared/ui';
import { ModePicker } from '@/shared/ui/ModePicker';
import { modes, type Mode } from './session';

const draftModes = {
  auto: { ...modes.auto, icon: Zap },
  smart: { ...modes.smart, icon: ShieldCheck },
  step: { ...modes.step, icon: Hand },
};

export function Composer({ initial, value, onValue, mode, onMode, onSend, disabled, focusToken, saving, generating, blocked, children, files }: {
  files?: SessionFileDraft;
  generating?: boolean;
  children?: ReactNode; blocked?: boolean; initial?: boolean; value: string; onValue: (value: string) => void; mode: Mode;
  onMode: (value: Mode) => void; onSend: (value: string) => void; disabled?: boolean; focusToken?: number; saving?: boolean;
}) {
  const input = useRef<HTMLTextAreaElement>(null);
  const file = useRef<HTMLInputElement>(null);
  const [error, setError] = useState('');
  const [reading, setReading] = useState(false);
  const limit = initial ? 500 : 4000;
  useLayoutEffect(() => {
    const el = input.current;
    if (el) { el.style.height = 'auto'; el.style.height = Math.min(el.scrollHeight, 136) + 'px'; }
  }, [value]);
  useLayoutEffect(() => {
    if (!initial || focusToken) input.current?.focus({ preventScroll: true });
  }, [focusToken, initial, disabled]);
  async function importText(document: File) {
    setError('');
    if (!/\.(md|txt)$/i.test(document.name) || document.size > limit * 4) {
      setError('请选择 ' + limit + ' 字以内的 TXT 或 Markdown 文档。'); return;
    }
    setReading(true);
    try {
      const text = [value, (await document.text()).trim()].filter(Boolean).join('\n');
      if (text.length > limit) setError('合并后超过 ' + limit + ' 字，请精简文档后重试。');
      else onValue(text);
    } catch { setError('文档读取失败，请重试。'); }
    finally { setReading(false); }
  }
  return <form className={'ab-composer' + (initial ? ' ab-initial' : '')} onSubmit={event => {
    event.preventDefault();
    if (!disabled && !blocked && !reading && !files?.reading && value.trim()) { setError(''); onSend(value.trim()); }
  }}>
    <SessionFileNotice draft={files} disabled={disabled || reading} showGuidance={!initial}/>
    <textarea ref={input} aria-label={initial ? '描述 Agent 创建需求' : '补充 Agent 创建要求'}
      placeholder={saving ? '正在保存…' : generating ? '创建助手回复中…' : initial ? '例如：创建能查询订单和物流的客服 Agent' : disabled ? '请先处理上方的变更…' : '继续补充要求，或直接编辑配置…'}
      rows={2} maxLength={limit} value={value} disabled={disabled || reading}
      onChange={event => { setError(''); onValue(event.target.value); }}
      onKeyDown={event => {
        if (event.key === 'Enter' && !event.shiftKey && !event.nativeEvent.isComposing && event.keyCode !== 229) {
          event.preventDefault(); event.currentTarget.form?.requestSubmit();
        }
      }}/>
    {error && <small role="alert">{error}</small>}
    <div>
      <SessionFilePicker draft={files} disabled={disabled || reading}/>
      <input type="file" hidden ref={file} accept=".md,.txt" onChange={event => {
        const selected = event.target.files?.[0]; event.target.value = '';
        if (selected) void importText(selected);
      }}/>
      <Tooltip content={'将 TXT / Markdown 内容填入输入框，最多 ' + limit + ' 字'}>
        <button type="button" className="ab-icon" aria-label="导入需求文本" disabled={disabled || reading} onClick={() => file.current?.click()}>{files?.enabled ? <FileInput/> : <Paperclip/>}</button>
      </Tooltip>
      <ModePicker disabled={disabled || saving} mode={mode} onChange={onMode} choices={draftModes}
        prefix="草稿" title="草稿修改方式" footer="仅控制助手怎样修改草稿，不影响 Agent 运行。新会话沿用上次选择。"/>
      {children}
      <button className="ab-send" type="submit" aria-label={initial ? '创建 Agent' : '发送补充要求'} disabled={disabled || blocked || reading || files?.reading || !value.trim()}><ArrowUp/></button>
    </div>
  </form>;
}
