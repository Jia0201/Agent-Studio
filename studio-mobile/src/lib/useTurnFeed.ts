import { useEffect, useEffectEvent, useRef, useState } from 'react';
import {
  authorizationLost, ChannelError, message, type AgentRunView, type ChannelClient, type SessionView,
} from './channel';
import {startFeed, subscribeTurn, type Feed, type Reply} from './turnStream';

type Options = {
  client: ChannelClient; sessionId: string; run?: AgentRunView; expired: boolean; knownIds?: Set<string>;
  applyRun: (run: AgentRunView) => void; applySession: (session: SessionView) => void;
  fail: (cause: unknown) => void;
};

export async function recoverSubmission(client: ChannelClient, sessionId: string, knownIds: Set<string>, signal: AbortSignal) {
  const state = await client.session(sessionId, signal);
  signal.throwIfAborted();
  if (state.runs.some(item => !knownIds.has(item.id))) return state;
}

export function useTurnFeed({client, sessionId, run, knownIds, expired, applyRun, applySession, fail}: Options) {
  const [reply, setReply] = useState<Reply>();
  const [issue, setIssue] = useState('');
  const [epoch, setEpoch] = useState(0);
  const latest = useRef<Feed | undefined>(undefined);
  const active = useRef<AbortController | undefined>(undefined);
  const runId = run?.id;
  const snapshot = useEffectEvent(() => run);
  const onRun = useEffectEvent(applyRun);
  const onSession = useEffectEvent(applySession);
  const onFailure = useEffectEvent(fail);

  useEffect(() => {
    if (!sessionId || expired || (!knownIds && !runId)) return;
    const controller = new AbortController();
    active.current = controller;
    const {signal} = controller;
    async function read() {
      try {
        if (knownIds) {
          // A turn without a run gets one recovery read. Further checks are user initiated.
          const state = await recoverSubmission(client, sessionId, knownIds, signal);
          if (signal.aborted) return;
          if (state) onSession(state);
          else setIssue('消息已接收，暂未查到回复。');
          return;
        }
        const initial = snapshot();
        if (!initial || initial.sessionId !== sessionId || initial.id !== runId) return;
        const previous = latest.current;
        const start = previous?.run.sessionId === sessionId && previous.run.id === runId ? previous : startFeed(initial);
        await subscribeTurn(client, start, signal, next => {
          if (signal.aborted) return;
          const lastRun = latest.current?.run;
          latest.current = next;
          setReply(next.reply);
          if (lastRun !== next.run) onRun(next.run);
        });
      } catch (cause) {
        if (signal.aborted) return;
        if (cause instanceof ChannelError && authorizationLost(cause.status, cause.code)) onFailure(cause);
        else setIssue(cause instanceof ChannelError ? message(cause) : '回复读取中断。');
      }
    }

    void read();
    return () => controller.abort();
  }, [client, sessionId, runId, knownIds, expired, epoch]);

  return {
    reply, issue,
    accept(receipt: AgentRunView) { latest.current = startFeed(receipt, true); },
    retry() { setIssue(''); setEpoch(value => value + 1); },
    clear() {
      active.current?.abort();
      latest.current = undefined;
      setReply(undefined);
      setIssue('');
      setEpoch(value => value + 1);
    },
  };
}
