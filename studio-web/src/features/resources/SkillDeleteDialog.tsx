import {useState} from 'react';
import {useMutation, useQueryClient} from '@tanstack/react-query';
import type {SkillWorkspaceSummary} from '@agent-studio/contracts/skill-workspace';
import {ApiError} from '@/shared/api/client';
import {clientUuid} from '@/shared/lib/uuid';
import {Button, Dialog, DialogContent, DialogDescription, DialogTitle, ErrorMessage} from '@/shared/ui';
import {deleteSkill} from './api/skillApi';
import {skillErrorText} from './lib/skillExecution';

type Props = {item: SkillWorkspaceSummary; onClose: () => void; onDeleted: (id: string) => void};

export function SkillDeleteDialog({item, onClose, onDeleted}: Props) {
  const [key] = useState(clientUuid);
  const client = useQueryClient();
  const removal = useMutation({
    mutationFn: () => deleteSkill(item, key),
    retry: false,
    onSuccess: () => onDeleted(item.id),
  });
  const {error, isPending} = removal;
  const code = error instanceof ApiError ? error.code : undefined;
  const stale = code === 'RESOURCE_VERSION_CONFLICT' || code === 'SKILL_NOT_FOUND';
  function close() {
    if (isPending) return;
    if (stale) void client.invalidateQueries({queryKey: ['skill-workspaces']});
    onClose();
  }
  return <Dialog open onOpenChange={open => { if (!open) close(); }}>
    <DialogContent className="rw-modal skill-delete-dialog">
      <DialogTitle>删除 Skill</DialogTitle>
      <DialogDescription>
        确认删除「{item.name}」？{item.publishedRevision !== '0' && '已发布的版本也会下架。'}此操作无法撤销。
      </DialogDescription>
      {error && <ErrorMessage message={code === 'SKILL_IN_USE' ? '此 Skill 仍被引用，暂时无法删除。'
        : stale ? '此 Skill 已发生变化，请关闭弹窗后重新核对。' : skillErrorText(error)}/>}
      <div className="rw-modal-actions">
        <Button disabled={isPending} onClick={close}>取消</Button>
        <Button className="studio-btn-danger" loading={isPending} loadingLabel="删除中…"
          disabled={!item.canEdit || stale || code === 'SKILL_IN_USE'} onClick={() => removal.mutate()}>确认删除</Button>
      </div>
    </DialogContent>
  </Dialog>;
}
