import { useEffect, useRef, useState } from 'react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { ApiError, type Actor } from '@/shared/api/client';
import { clientUuid } from '@/shared/lib/uuid';
import { fields, readGateway, saveGateway, validField, type Policy } from './modelGatewayPolicy';
import { isForbidden } from './settingsApi';

function denied(error: unknown) {
  return isForbidden(error) || (error instanceof ApiError && error.status === 401);
}

export function useGatewaySettings({ userId, workspaceId }: Pick<Actor, 'userId' | 'workspaceId'>) {
  const client = useQueryClient();
  const key = ['settings', 'model-gateway', userId, workspaceId];
  const [revoked, setRevoked] = useState(false);
  const query = useQuery({
    queryKey: key, queryFn: ({ signal }) => readGateway(signal), enabled: !revoked,
    retry: false, gcTime: 0, staleTime: 0, refetchOnWindowFocus: false, refetchOnReconnect: false,
  });
  const forbidden = revoked || denied(query.error);
  useEffect(() => {
    if (!forbidden) return;
    setRevoked(true);
    client.removeQueries({ queryKey: ['settings', 'model-gateway', userId, workspaceId], exact: true });
  }, [client, forbidden, userId, workspaceId]);
  const save = useMutation({ mutationFn: saveGateway, retry: false, gcTime: 0 });
  const inFlight = useRef(false);
  const pending = useRef<Parameters<typeof saveGateway>[0] | undefined>(undefined);
  const [edits, setEdits] = useState<Partial<Record<keyof Policy, string>>>({});
  const policy = query.data?.policy;
  const dirty = !!policy && fields.some(f => edits[f.key] != null && edits[f.key] !== String(policy[f.key]));
  const busy = query.isFetching || save.isPending;
  const needsRead = save.isError && !(save.error instanceof ApiError && save.error.status === 400);
  const locked = busy || needsRead;
  const value = (key: keyof Policy) => edits[key] ?? String(policy?.[key] ?? '');
  const canSave = !locked && dirty && fields.every(f =>
    policy?.[f.key] === undefined ? edits[f.key] == null : validField(value(f.key), f));

  function change(key: keyof Policy, next: string) {
    if (locked) return;
    save.reset();
    setEdits(old => ({ ...old, [key]: next === String(policy?.[key]) ? undefined : next }));
  }

  function reset() {
    save.reset();
    setEdits({});
  }

  async function refresh() {
    if (inFlight.current) return;
    const result = await query.refetch();
    if (!result.isSuccess) return;
    if (pending.current?.policy.revision !== result.data.policy.revision) pending.current = undefined;
    // Reconcile only edited fields. Never copy stale, untouched limits over a concurrent update.
    setEdits(old => Object.fromEntries(Object.entries(old).filter(([key, next]) =>
      next != null && next !== String(result.data.policy[key as keyof Policy]))));
    save.reset();
  }

  function submit() {
    if (!policy || !canSave || inFlight.current) return;
    const next: Policy = { revision: policy.revision, rpm: Number(value('rpm')),
      concurrency: Number(value('concurrency')), timeoutSeconds: Number(value('timeoutSeconds')) };
    if (policy.rps !== undefined) next.rps = Number(value('rps'));
    const prior = pending.current;
    if (!prior || prior.policy.revision !== next.revision || fields.some(f => next[f.key] !== prior.policy[f.key])) {
      pending.current = { policy: next, key: clientUuid() };
    }
    inFlight.current = true;
    save.mutate(pending.current!, {
      onSuccess(result) {
        pending.current = undefined;
        client.setQueryData(key, result);
        setEdits({});
      },
      onError(error) { if (denied(error)) setRevoked(true); },
      onSettled() { inFlight.current = false; },
    });
  }

  return { query, forbidden, save, locked, busy, dirty, needsRead, canSave, change, value, reset, submit, refresh };
}
