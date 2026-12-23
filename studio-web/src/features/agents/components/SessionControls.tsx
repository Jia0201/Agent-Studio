import { useEffect, useState } from 'react';
import { Check, Copy, MessageSquarePlus, PanelLeft } from 'lucide-react';
import { Tooltip } from '@/shared/ui';

export type HistoryControl = { open: boolean; toggle: () => void };

export function HistoryButton({open, toggle}: HistoryControl) {
  return <Tooltip content={open ? '收起历史会话' : '查看历史会话'}>
    <button className="as-chat-tool-btn" type="button" aria-label="历史会话"
      aria-expanded={open} onClick={toggle}>
      <PanelLeft aria-hidden="true"/>
    </button>
  </Tooltip>;
}

export function SessionBadge({sessionId}: {sessionId?: string | null}) {
  const [copied, setCopied] = useState<string>();
  useEffect(() => {
    if (!copied) return;
    const timer = setTimeout(() => setCopied(undefined), 1600);
    return () => clearTimeout(timer);
  }, [copied]);

  const id = sessionId && sessionId !== '发送后创建' && sessionId !== '未创建' ? sessionId : undefined;
  const done = !!id && copied === id;
  async function copySession() {
    if (!id) return;
    try {
      await navigator.clipboard.writeText(id);
      setCopied(id);
    } catch {
      setCopied(undefined);
    }
  }
  return <div className="as-chat-session-pill">
    <span className="as-chat-session-pill__label">会话</span>
    <code title={id}>{id && id.length > 12 ? id.slice(0,12)+'…' : id || '新会话'}</code>
    {id && <Tooltip content={done ? '已复制会话 ID' : '复制会话 ID'}>
      <button type="button" className="as-chat-copy-btn" aria-label="复制会话 ID" onClick={copySession}>
        {done ? <Check /> : <Copy />}
      </button>
    </Tooltip>}
  </div>;
}

export function NewSessionButton({disabled, onClick}: {disabled?: boolean; onClick: () => void}) {
  return <button className="as-chat-new-btn" type="button" aria-label="新会话" disabled={disabled} onClick={onClick}>
    <MessageSquarePlus aria-hidden="true"/>
    <span>新会话</span>
  </button>;
}
