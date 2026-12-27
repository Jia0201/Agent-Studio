import { useState } from 'react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import type { McpWorkspaceSummary } from '@agent-studio/contracts/mcp/workspace';
import { type Actor, ApiError, errorText } from '@/shared/api/client';
import { clientUuid } from '@/shared/lib/uuid';
import { Button, Dialog, DialogContent, DialogDescription, DialogTitle, ErrorMessage, StudioQueryError } from '@/shared/ui';
import { deleteMcp, getMcp } from './api/mcpApi';

type Props = {
  item: McpWorkspaceSummary;
  close: () => void;
  onDeleted: () => void;
};

function deletionError(error: unknown) {
  if (error instanceof ApiError) {
    if (error.code === 'MCP_WORKSPACE_IN_USE') return '智能体、已发布版本或历史会话仍在使用此 MCP，暂时无法删除。';
    if (error.code === 'RESOURCE_VERSION_CONFLICT') return '配置已更新，请关闭后重新确认。';
  }
  return errorText(error);
}

export function McpDeleteDialog({ item, close, onDeleted }: Props) {
  // Keep the displayed revision stable even if focus changes while confirming or retrying.
  const [key] = useState(clientUuid);
  const actor = useQueryClient().getQueryData<Actor>(['actor']);
  const detail = useQuery({
    queryKey: ['mcp-delete-confirmation', actor?.userId, actor?.workspaceId, item.id, key],
    queryFn: ({ signal }) => getMcp(item.id, signal),
    retry: false,
    staleTime: Infinity,
    gcTime: 0,
  });
  const removal = useMutation({
    mutationFn: (revision: string) => deleteMcp(item.id, revision, key),
    retry: false,
    onSuccess: onDeleted,
  });
  const busy = removal.isPending;
  const data = detail.data;
  return (
    <Dialog open onOpenChange={open => { if (!open && !busy) close(); }}>
      <DialogContent className="rw-modal mcp-dialog-sm">
        <DialogTitle>删除 MCP</DialogTitle>
        <DialogDescription>
          确认删除「{data?.workspace.name ?? item.name}」？{data?.publication && '已发布的工具也将下架。'}此操作无法撤销。
        </DialogDescription>
        {detail.isPending && <p role="status">正在读取配置…</p>}
        {detail.isError && <StudioQueryError error={detail.error} retry={() => detail.refetch()} busy={detail.isFetching} />}
        {data && !data.capabilities.edit && <ErrorMessage message="当前账号无权删除此 MCP。" />}
        {removal.error && <ErrorMessage message={deletionError(removal.error)} />}
        <div className="rw-modal-actions">
          <Button disabled={busy} onClick={close}>取消</Button>
          <Button className="studio-btn-danger" loading={busy} loadingLabel="删除中…"
            disabled={!data?.capabilities.edit || !data.draft.revision || data.workspace.id !== item.id}
            onClick={() => data && removal.mutate(data.draft.revision)}>确认删除</Button>
        </div>
      </DialogContent>
    </Dialog>
  );
}
