import { useCallback, useEffect, useRef, useState } from 'react';
import { useNavigate } from 'react-router';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { LoginPage } from '@/features/auth/LoginPage';
import {
  restoreWorkbench,
  seedEntry,
  warmAfterLogin,
  type Entry,
} from '@/features/resources/lib/resourceEntry';
import { StudioBrandMark } from '@/layout/AgentSidebar';
import { StudioLayout } from '@/layout/StudioLayout';
import { HOME_HREF } from '@/router';
import { ApiError, errorText, type Actor } from '@/shared/api/client';
import { Button, ErrorMessage } from '@/shared/ui';

export function App() {
  const client = useQueryClient();
  const navigate = useNavigate();
  const actor = useQuery({
    queryKey: ['actor'],
    queryFn: ({ signal }) => restoreWorkbench(client, signal),
  });
  const [entering, setEntering] = useState<{
    workspaceName?: string;
    fading?: boolean;
  } | null>(null);
  const [justEntered, setJustEntered] = useState(false);
  const enterTimers = useRef<number[]>([]);

  const clearEnterTimers = useCallback(() => {
    enterTimers.current.forEach((id) => window.clearTimeout(id));
    enterTimers.current = [];
  }, []);
  useEffect(() => clearEnterTimers, [clearEnterTimers]);

  const endSession = useCallback(() => {
    clearEnterTimers();
    setEntering(null);
    setJustEntered(false);
    void client.cancelQueries();
    client.setQueryData(['actor'], null);
    void navigate(HOME_HREF, { replace: true });
    client.removeQueries({ predicate: (query) => query.queryKey[0] !== 'actor' });
  }, [clearEnterTimers, client, navigate]);

  useEffect(() => {
    window.addEventListener('studio:session-expired', endSession);
    return () =>
      window.removeEventListener('studio:session-expired', endSession);
  }, [endSession]);

  const handleLogin = useCallback(
    (authenticated?: Actor, entry?: Entry) => {
      void navigate(HOME_HREF, { replace: true });
      const commit = () => {
        if (authenticated) {
          if (
            entry &&
            entry.actor.userId === authenticated.userId &&
            entry.actor.workspaceId === authenticated.workspaceId
          ) {
            seedEntry(client, entry);
          }
          client.setQueryData(['actor'], authenticated);
          if (!entry) warmAfterLogin(client, authenticated);
        } else {
          void client.invalidateQueries({ queryKey: ['actor'] });
        }
      };

      const reduced =
        typeof matchMedia !== 'undefined' &&
        matchMedia('(prefers-reduced-motion: reduce)').matches;
      if (reduced) {
        commit();
        return;
      }

      if (authenticated) {
        if (
          entry &&
          entry.actor.userId === authenticated.userId &&
          entry.actor.workspaceId === authenticated.workspaceId
        ) {
          seedEntry(client, entry);
        } else {
          warmAfterLogin(client, authenticated);
        }
      }

      clearEnterTimers();
      setEntering({ workspaceName: authenticated?.workspaceName });
      enterTimers.current.push(
        window.setTimeout(
          () =>
            setEntering((current) =>
              current ? { ...current, fading: true } : null
            ),
          620
        ),
        window.setTimeout(() => {
          setJustEntered(true);
          setEntering(null);
          commit();
        }, 820),
        window.setTimeout(() => setJustEntered(false), 1400)
      );
    },
    [clearEnterTimers, client, navigate]
  );

  if (entering) {
    return (
      <main
        className={`login-entering ${entering.fading ? 'is-fading' : ''}`}
        role="status"
        aria-busy="true"
      >
        <div className="login-entering-card">
          <div className="login-entering-mark" aria-hidden="true">
            <StudioBrandMark />
          </div>
          <strong>正在进入工作台</strong>
          <span>{entering.workspaceName || 'AgentStudio'}</span>
          <div className="login-entering-bar">
            <i />
          </div>
        </div>
      </main>
    );
  }

  if (actor.isPending) {
    return (
      <div className="boot-state" role="status" aria-busy="true">
        正在验证登录状态…
      </div>
    );
  }

  if (
    actor.isError &&
    !(actor.error instanceof ApiError && actor.error.status === 401)
  ) {
    return (
      <main className="boot-state auth-error">
        <ErrorMessage message={`登录状态验证失败：${errorText(actor.error)}`} />
        <Button
          loading={actor.isFetching}
          loadingLabel="验证中…"
          onClick={() => void actor.refetch()}
        >
          重新验证
        </Button>
      </main>
    );
  }

  if (!actor.data) {
    return <LoginPage onLogin={handleLogin} />;
  }

  return (
    <StudioLayout
      key={`${actor.data.userId}:${actor.data.workspaceId}`}
      actor={actor.data}
      logout={endSession}
      justEntered={justEntered}
    />
  );
}
