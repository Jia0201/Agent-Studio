import { useEffect, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { idSchema } from '@agent-studio/contracts/legacy/index';
import { ApiError, apiResponse } from '@/shared/api/client';
import { workbenchScope } from '@/shared/api/workbenchServices';

export const MAX_IMAGE_BYTES = 32 * 1024 * 1024;
const imageTypes = new Set(['image/png', 'image/jpeg', 'image/webp']);

async function readImage(id: string, signal: AbortSignal) {
  const response = await apiResponse(`/artifacts/${id}`, {
    cache: 'no-store', redirect: 'error', signal,
  });
  const type = response.headers.get('content-type')?.split(';')[0].trim().toLowerCase();
  if (!type || !imageTypes.has(type) || Number(response.headers.get('content-length')) > MAX_IMAGE_BYTES) {
    await response.body?.cancel();
    return null;
  }
  const blob = await response.blob();
  return blob.size > 0 && blob.size <= MAX_IMAGE_BYTES ? blob : null;
}

export function useAttachmentImage(id: string) {
  const scope = workbenchScope(useQueryClient());
  const valid = Boolean(scope[0] && scope[1]) && idSchema.safeParse(id).success;
  const { data, error, isFetching, refetch } = useQuery({
    queryKey: ['playground-attachment', ...scope, id],
    queryFn: ({ signal }) => readImage(id, signal),
    enabled: valid,
    retry: false,
    retryOnMount: false,
    networkMode: 'always',
    // Share bytes between the composer, pending turn and both model columns.
    staleTime: Infinity,
    gcTime: 1000,
  });
  const [preview, setPreview] = useState<{ blob: Blob; url: string }>();
  const [broken, setBroken] = useState<string>();
  useEffect(() => {
    if (!data) {
      setPreview(undefined);
      return;
    }
    const url = URL.createObjectURL(data);
    setPreview({ blob: data, url });
    return () => URL.revokeObjectURL(url);
  }, [data]);

  // Never show a previous workspace's URL while the new image is being decoded.
  const src = preview && preview.blob === data ? preview.url : undefined;
  if (!valid || data === null) return { message: '图片不可用' };
  if (!isFetching && (error || (src && broken === src))) {
    if (error instanceof ApiError) {
      if (error.status === 401) return { message: '登录已过期' };
      if (error.status === 403) return { message: '无权查看' };
      if (error.status === 404 || error.status === 410) return { message: '图片不可用' };
    }
    return { message: '加载失败', retry: () => void refetch() };
  }
  if (!src || broken === src) return { loading: true };
  return { src, onError: () => setBroken(src) };
}
