import { useRef, useState } from 'react';
import { api, ApiError } from '@/shared/api/client';
import { checkedReceipt, deliveryUnknown } from './replyStream';
import {
  checkSessionIdentity, dispatchKey, sessionPath, writeQueue,
  type Command, type QueueMutation, type Session,
} from './session';

export type Message = {
  id: string;
  sessionId: string;
  command: Extract<Command, { action: 'message' }>;
  stored?: boolean;
  attachmentNames?: string[];
  failed?: string;
  first?: boolean;
};
type Mutation = { session: string; key: string; body: QueueMutation };

function storedMessage(sessionId: string, id: string, first: boolean, input: string,
  attachmentNames?: string[], failed?: string): Message {
  return { id, sessionId, first, stored: true, command: { action: 'message', input }, attachmentNames, failed };
}

// A lost acknowledgement may already have been consumed by another tab.
async function acknowledged({ session, key, body }: Mutation, deploymentId?: string) {
  try {
    const result = await api<Session>(sessionPath(session));
    checkSessionIdentity(result, session, body.action === 'start' ? body.builderDeploymentId : deploymentId);
    if (!result.queue) deliveryUnknown();
    const present = result.queue.items.some(item => item.id === key);
    if (body.action === 'remove') return present ? undefined : result;
    if (result.lastRequestKey === dispatchKey(key)) return checkedReceipt(result);
    return present ? result : undefined;
  } catch (cause) {
    if (cause instanceof ApiError && cause.status === 404 && body.action === 'start') return undefined;
    throw cause;
  }
}

export function useBuilderQueue(deploymentId: string | undefined, onStored: (change: Mutation, snapshot?: Session) => void,
  onError: (error: unknown) => void) {
  const [outbox, setOutbox] = useState<Message[]>([]);
  const [running, setRunning] = useState<string>();
  const [writing, setWriting] = useState(false);
  const [retryWrite, setRetryWrite] = useState<Mutation>();
  const mutation = useRef<symbol | undefined>(undefined);
  const drop = (id: string) => setOutbox(items => items.filter(item => item.id !== id));
  const append = (item: Message) => setOutbox(items => [...items, item]);

  function restore(sessionId: string, queue: NonNullable<Session['queue']>) {
    setOutbox(queue.items.map(item => storedMessage(
      sessionId, item.id, item.action === 'start', item.input, item.attachmentNames,
      item.state === 'failed' ? item.error || 'BUILDER_OPERATION_FAILED' : undefined,
    )));
    setRunning(queue.runningKey);
  }

  function resetQueue() {
    setOutbox([]);
    setRunning(undefined);
    setRetryWrite(undefined);
    setWriting(false);
  }

  function apply({ session, key, body }: Mutation) {
    if (body.action === 'remove') {
      drop(key);
    } else if (body.action === 'retry') {
      setOutbox(items => items.map(item => item.id === body.previous
        ? { ...item, id: key, failed: undefined } : item));
    } else {
      append(storedMessage(session, key, body.action === 'start', body.input, body.attachments?.map(f => f.name)));
    }
  }

  async function persist(session: string, key: string, body: QueueMutation) {
    if (mutation.current) return;
    const token = mutation.current = Symbol();
    const change = { session, key, body };
    setWriting(true);
    let checking = retryWrite?.key === key && retryWrite.session === session;
    try {
      const snapshot = checking ? await acknowledged(change, deploymentId) : undefined;
      if (mutation.current !== token) return;
      checking = false;
      if (!snapshot) await writeQueue(session, key, body);
      if (mutation.current !== token) return;
      setRetryWrite(undefined);
      apply(change);
      onStored(change, snapshot);
    } catch (cause) {
      if (mutation.current !== token) return;
      const uncertain = checking || !(cause instanceof ApiError) || cause.status >= 500 || cause.status === 408
        || (cause.code ?? cause.message) === 'BUILDER_DELIVERY_RESULT_UNKNOWN';
      setRetryWrite(uncertain ? change : undefined);
      onError(cause);
    } finally {
      if (mutation.current === token) {
        mutation.current = undefined;
        setWriting(false);
      }
    }
  }

  return {
    outbox, running, writing, mutation, retryWrite, persist, drop, append, restore, resetQueue,
    retry: retryWrite ? () => persist(retryWrite.session, retryWrite.key, retryWrite.body) : undefined,
  };
}
