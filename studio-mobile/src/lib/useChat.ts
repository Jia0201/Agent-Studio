import { useEffect, useRef, useState } from 'react';
import { attachmentsVisible } from '@agent-studio/contracts/h5-control';
import type { SessionFileInput } from '@agent-studio/contracts/legacy/agent/sandbox';
import { useChannelFiles } from '@/components/SessionFiles';
import { connectionExpired } from './feedback';
import {
  activeRun, authorizationLost, ChannelError, message, submissionUnknown,
  type AgentRunView, type ChannelClient, type MobilePresentation, type MobileRunResponse,
} from './channel';
import { useTurnFeed } from './useTurnFeed';

type Outgoing = {input: string; files: Pick<File, 'name' | 'size'>[]};
type Submission = {
  key: string;
  body: SessionFileInput & {input: string; sessionId?: string};
  fromComposer: boolean;
  outgoing: Outgoing;
};
type Accepted = {knownIds: Set<string>; outgoing: Outgoing};
const byTime = (a: AgentRunView, b: AgentRunView) => a.createdAt && b.createdAt
  ? a.createdAt.localeCompare(b.createdAt) : Number(!a.createdAt) - Number(!b.createdAt);

export function acceptedTurn(result: MobileRunResponse, current?: {sessionId: string; presentation: MobilePresentation}) {
  const id = result.sessionId ?? result.run?.sessionId;
  if (!id || (current && current.sessionId !== id) || (!result.run && !result.accepted)
    || (result.run && (result.run.sessionId !== id || !result.run.id))
    || (!current && !result.presentation?.document)) throw new Error('Invalid receipt');
  return {sessionId:id, run:result.run, presentation:current?.presentation ?? result.presentation};
}

export function updateRun(previous: AgentRunView[], next: AgentRunView) {
  const index = previous.findIndex(item => item.id === next.id);
  if (index === -1) return [...previous, next];
  if (previous[index] === next) return previous;
  const updated = previous.slice();
  updated[index] = next;
  return updated;
}

export function useChat(client: ChannelClient, initial: MobilePresentation, expiresAt: string) {
  const preview = client.preview;
  const [presentation, setPresentation] = useState(initial);
  const [sessionId, setSessionId] = useState('');
  const [runs, setRuns] = useState<AgentRunView[]>([]);
  const [draft, setDraft] = useState('');
  const [error, setError] = useState('');
  const [expired, setExpired] = useState(false);
  const [pending, setPending] = useState<Submission>();
  const [submitting, setSubmitting] = useState(false);
  const [accepted, setAccepted] = useState<Accepted>();
  const [pendingFiles, setPendingFiles] = useState<Outgoing['files']>();
  const [loading, setLoading] = useState(false);
  const [cancelPending, setCancelPending] = useState(false);
  const generation = useRef(0);
  const posting = useRef(false);
  const navigating = useRef(false);

  const run = [...runs].reverse().find(activeRun) ?? runs.at(-1);
  const working = activeRun(run);
  const fail = (cause: unknown) => {
    setError(message(cause));
    if (cause instanceof ChannelError && authorizationLost(cause.status, cause.code)) setExpired(true);
  };
  useEffect(() => {
    const timer = setTimeout(() => {
      client.clear();
      setError(connectionExpired);
      setExpired(true);
    }, Math.max(0, Date.parse(expiresAt) - Date.now()));
    return () => { generation.current++; clearTimeout(timer); };
  }, [client, expiresAt]);

  const files = useChannelFiles(client, expired || !attachmentsVisible(presentation.document), fail);
  const filesLocked = working || !!accepted || !!pending || expired || loading || files.reading;
  const applyRun = (next: AgentRunView) => setRuns(previous => updateRun(previous, next));
  const feed = useTurnFeed({
    client, sessionId, run: working ? run : undefined, expired,
    knownIds: accepted?.knownIds, applyRun, fail,
    applySession: state => {
      setRuns([...state.runs].sort(byTime));
      setPresentation(state.presentation);
      setAccepted(undefined);
    },
  });

  async function submit(request: Submission) {
    if (posting.current || navigating.current || expired) return;
    const stamp = generation.current;
    posting.current = true;
    setPending(request);
    setSubmitting(true);
    setError('');
    try {
      const receipt = await client.send(request.body, request.key);
      if (stamp !== generation.current) return;
      const result = acceptedTurn(receipt, sessionId ? {sessionId, presentation} : undefined);
      setSessionId(result.sessionId);
      setPresentation(result.presentation);
      setPendingFiles(result.run && !result.run.attachments?.length ? request.outgoing.files : undefined);
      if (result.run) {
        feed.accept(result.run);
        applyRun(result.run);
      } else setAccepted({knownIds: new Set(runs.map(item => item.id)), outgoing: request.outgoing});
      if (request.fromComposer) {
        files.clear();
        setDraft('');
      }
      setPending(undefined);
      return true;
    } catch (cause) {
      // Keep an uncertain submission intact for explicit, same-key reconciliation.
      // Definitive rejection reveals the original composer draft and files again.
      if (stamp === generation.current && !submissionUnknown(cause)) {
        setPending(undefined);
        fail(cause);
      }
    } finally {
      posting.current = false;
      if (stamp === generation.current) setSubmitting(false);
    }
  }

  function send(followUp?: string) {
    const fromComposer = followUp === undefined;
    const input = (followUp ?? draft).trim();
    if (!input || filesLocked) return;
    return submit({
      key: crypto.randomUUID(), fromComposer,
      body: {input, ...(fromComposer ? files.payload : {}), ...(sessionId ? {sessionId} : {})},
      outgoing: {input, files: fromComposer ? files.files.map(({name, size}) => ({name, size})) : []},
    });
  }

  async function navigate(id = '') {
    if (posting.current || pending || expired || navigating.current) return false;
    if (!client.authenticated) {
      fail(new ChannelError(401, 'CHANNEL_EXPIRED', connectionExpired));
      return false;
    }
    navigating.current = true;
    if (id || !preview) setLoading(true);
    setError('');
    try {
      // The host reauthorizes on configuration changes. Never reuse a selected historical presentation.
      const state = id ? await client.session(id)
        : {presentation: preview ? initial : await client.presentation(), runs: []};
      generation.current++;
      files.clear();
      setPresentation(state.presentation);
      setSessionId(id);
      setRuns([...state.runs].sort(byTime));
      setAccepted(undefined);
      setPendingFiles(undefined);
      setDraft('');
      setCancelPending(false);
      setError('');
      feed.clear();
      return true;
    } catch (cause) {
      fail(cause);
      return false;
    } finally {
      navigating.current = false;
      setLoading(false);
    }
  }

  async function cancel() {
    if (!run || !working || cancelPending || expired) return;
    const stamp = generation.current;
    setCancelPending(true);
    try {
      await client.cancel(sessionId, run.id);
    } catch (cause) {
      if (stamp === generation.current) fail(cause);
    } finally {
      if (stamp === generation.current) setCancelPending(false);
    }
  }

  return {
    presentation, sessionId, runs, run, working, feed, files, filesLocked, pendingFiles,
    expired, fail, error, loading, cancelPending, cancel, navigate, submitting, send,
    navigationLocked: !!pending || loading || expired,
    outgoing: pending?.outgoing ?? accepted?.outgoing,
    unknown: !!pending && !submitting, reconcile: () => pending && submit(pending),
    // Mask immediately, before posting, without discarding a rejected draft or a new card action's draft.
    hideDraft: !!pending?.fromComposer, input: pending?.fromComposer ? '' : draft, setInput: setDraft,
  };
}
