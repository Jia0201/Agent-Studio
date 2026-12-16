import { useRef, useState } from 'react';
import { TextQuote } from 'lucide-react';
import { Button, Tooltip } from '@/shared/ui';
import { PromptTemplatePickerDialog } from './PromptTemplatePickerDialog';
import type { PromptOperation } from '@/shared/lib/promptTypes';

/** 只写入所属字段；不保存草稿、不提交运行，也不执行 Skill 内容。 */
export function PromptFieldButton({ operation, value, onChange, targetId, disabled = false }: {
  operation: PromptOperation; value: string; onChange: (value: string) => void; targetId: string; disabled?: boolean;
}) {
  const [open, setOpen] = useState(false);
  const inserted = useRef(false);
  return <><Tooltip content="选择提示词"><Button type="button" size="icon" variant="ghost" aria-label="选择提示词" disabled={disabled} onClick={() => setOpen(true)}><TextQuote/></Button></Tooltip>
    <PromptTemplatePickerDialog open={open} onOpenChange={next => {
      setOpen(next);
      if (!next && inserted.current) {
        inserted.current = false;
        // 在 Dialog 的焦点恢复之后，将焦点送回真正的编辑字段。
        requestAnimationFrame(() => document.getElementById(targetId)?.focus());
      }
    }} operation={operation} currentValue={value} onApply={next => { inserted.current = true; onChange(next); }}/>
  </>;
}
