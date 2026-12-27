import { useEffect, useRef, useState } from 'react';
import { agentIconSchema, type AgentIcon } from '@agent-studio/contracts/legacy/agent/applications';
import { api, ApiError, errorText } from '@/shared/api/client';

const formats = ['image/png', 'image/jpeg', 'image/webp'];

/** Both editors store an immutable private asset reference, never the source image. */
export function useIconUpload(onUpload: (icon: Extract<AgentIcon, {kind: 'upload'}>) => void) {
  const fileInput = useRef<HTMLInputElement>(null);
  const request = useRef<AbortController | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  useEffect(() => () => request.current?.abort(), []);

  async function upload(file?: File) {
    if (!file || request.current) return;
    if (!formats.includes(file.type) || !file.size || file.size > 5 * 1024 * 1024) {
      setError('请选择不超过 5MB 的 PNG、JPEG 或 WebP 图片');
      return;
    }
    const controller = new AbortController();
    request.current = controller;
    setBusy(true);
    setError('');
    try {
      const body = new FormData();
      body.append('file', file);
      const response = await api<unknown>('/agent-icons', {method: 'POST', body, signal: controller.signal});
      const icon = agentIconSchema.safeParse(response);
      if (!icon.success || icon.data.kind !== 'upload') throw new Error('图标上传结果无效');
      if (!controller.signal.aborted) onUpload(icon.data);
    } catch (cause) {
      if (!controller.signal.aborted) {
        setError(cause instanceof ApiError && cause.code === 'INVALID_AGENT_ICON'
          ? '无法读取图片，请更换文件' : errorText(cause));
      }
    } finally {
      request.current = null;
      if (!controller.signal.aborted) setBusy(false);
    }
  }

  return {
    busy, error, clearError: () => setError(''), choose: () => fileInput.current?.click(),
    input: {
      ref: fileInput, hidden: true, type: 'file', disabled: busy, accept: formats.join(','),
      onChange: (event: React.ChangeEvent<HTMLInputElement>) => {
        void upload(event.target.files?.[0]);
        event.target.value = '';
      },
    },
  };
}
