import { useCallback, useEffect, useRef, useState } from 'react';
import { useInRouterContext, useLocation } from 'react-router';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { RefreshCw } from 'lucide-react';
import {
  Button,
  Dialog,
  DialogContent,
  DialogDescription,
  DialogTitle,
  ErrorMessage,
} from '@/shared/ui';
import type { H5Notice } from '@agent-studio/contracts/h5-control';
import { api, errorText } from '@/shared/api/client';
import { clientUuid } from '@/shared/lib/uuid';
import {
  commitStudioLocation,
  currentSearchParams,
  subscribeLocationChange,
} from '@/router';
import { homeList } from './api/mobileHomeQueries';
import { LegacyH5Experience } from './LegacyH5Experience';
import { useNavigationGuard } from '@/features/studio/useNavigationGuard';
import { ExperienceList } from './ExperienceList';
import {
  ExperienceWorkspace,
  type PreviewBinding,
} from './ExperienceWorkspace';
import { HomePicker } from './HomePicker';
import {
  CreateExperienceDialog,
  type CreateExperienceInput,
} from './CreateDialog';
import { PublishDialog } from './PublishDialog';
import { H5Frame, previewUrl, type H5FrameHandle } from './H5Frame';
import * as service from './api/experienceApi';
import {
  unavailableCapabilities,
  type AgentChoice,
  type ExperienceDetail,
  type ExperienceDraft,
  type HomeChoice,
  type PublishSettings,
} from './types';
import './styles/experience.css';

const empty: CreateExperienceInput = { name: '', homeId: '', applicationId: '' };
const params = () => currentSearchParams();
type Attempt<T> = { body: T; key: string };

function useExperienceSearchParams() {
  const inRouter = useInRouterContext();
  // Safe hook usage: inRouter is constant for the component's lifetime inside BrowserRouter vs unit tests.
  const routerSearch = inRouter ? useLocation().search : null;
  const [fallbackSearch, setFallbackSearch] = useState(() =>
    typeof window === 'undefined' ? '' : window.location.search
  );

  useEffect(() => {
    const sync = () =>
      setFallbackSearch(
        typeof window === 'undefined' ? '' : window.location.search
      );
    return subscribeLocationChange(sync);
  }, []);

  return new URLSearchParams(routerSearch ?? fallbackSearch);
}

export function ExperiencePage({
  onHref = (href) => commitStudioLocation(href),
}: {
  onHref?: (href: string) => void;
}) {
  const client = useQueryClient();
  const query = useExperienceSearchParams();
  const [searchInput, setSearchInput] = useState(
    () => query.get('search') ?? ''
  );

  const id = query.get('experience') ?? '';
  const legacyHome = query.get('home') ?? '';
  const search = query.get('search') ?? '';
  const page = Math.max(
    1,
    Math.min(100000, Math.floor(Number(query.get('page')) || 1))
  );

  const navigate = (
    changes: Record<string, string | null>,
    replace = false
  ) => {
    const next = params();
    for (const [key, value] of Object.entries(changes)) {
      if (value === null || value === '') next.delete(key);
      else next.set(key, value);
    }
    const href = '/experience' + (next.size ? '?' + next : '');
    if (replace) commitStudioLocation(href, true);
    else onHref(href);
  };

  useEffect(() => setSearchInput(search), [search]);

  useEffect(() => {
    if (searchInput === search) return;
    const timer = setTimeout(
      () => navigate({ search: searchInput, page: null }, true),
      300
    );
    return () => clearTimeout(timer);
  }, [searchInput, search]);

  const list = useQuery({
    queryKey: ['experiences', search, page],
    queryFn: () => service.listExperiences(search, page),
    enabled: !legacyHome,
    staleTime: 30000,
    retry: false,
  });
  const caps = list.data?.capabilities ?? unavailableCapabilities;

  const homes = useQuery(homeList(client));
  const agents = useQuery({
    queryKey: ['studio-gallery'],
    queryFn: () =>
      api<{ items: Omit<AgentChoice, 'available'>[] }>('/studio/gallery'),
    staleTime: 30000,
  });

  const homeChoices: HomeChoice[] = (homes.data?.items ?? []).map((item) => ({
    ...item,
    available: Boolean(item.publishedVersionId),
  }));
  const agentChoices: AgentChoice[] = (agents.data?.items ?? []).map(
    (item) => ({ ...item, available: true })
  );

  const detail = useQuery({
    queryKey: ['experience', id],
    queryFn: () => service.getExperience(id),
    enabled: !!id,
    retry: false,
  });

  const [draft, setDraft] = useState<ExperienceDraft | null>(null);
  const [editId, setEditId] = useState('');
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState('');
  const [notice, setNotice] = useState('');
  const [saveUnknown, setSaveUnknown] = useState(false);
  const [publishUnknown, setPublishUnknown] = useState(false);
  const [publishOpen, setPublishOpen] = useState(false);
  const [unpublishOpen, setUnpublishOpen] = useState(false);
  const [homeOpen, setHomeOpen] = useState(false);
  const [homeFor, setHomeFor] = useState<'draft' | 'create'>('draft');

  const dirty =
    !!draft &&
    !!detail.data &&
    (draft.name !== detail.data.draft.name ||
      draft.homeId !== detail.data.draft.homeId ||
      draft.applicationId !== detail.data.draft.applicationId);
  const dirtyRef = useRef(dirty);
  dirtyRef.current = dirty;

  useEffect(() => {
    if (!detail.data) return;
    if (editId !== id || !dirtyRef.current) {
      setDraft(detail.data.draft);
      setEditId(id);
    }
  }, [detail.data, id, editId]);

  useEffect(() => {
    setError('');
    setNotice('');
    setSaveUnknown(false);
    setPublishUnknown(false);
  }, [id]);

  const [createOpen, setCreateOpen] = useState(false);
  const [createValue, setCreateValue] = useState<CreateExperienceInput>(empty);
  const [createError, setCreateError] = useState('');
  const [createUnknown, setCreateUnknown] = useState(false);
  const [creating, setCreating] = useState(false);

  const createAttempt = useRef<Attempt<CreateExperienceInput> | null>(null);
  const saveAttempt = useRef<Attempt<ExperienceDraft> | null>(null);
  const publishAttempt = useRef<
    Attempt<{ revision: string; settings: PublishSettings }> | null
  >(null);
  const offlineAttempt = useRef<Attempt<string> | null>(null);

  const [historyOpen, setHistoryOpen] = useState(
    () =>
      typeof matchMedia === 'undefined' ||
      !matchMedia('(max-width:1120px)').matches
  );
  const [connected, setConnected] = useState(false);
  const [switching, setSwitching] = useState(false);
  const [newConfirm, setNewConfirm] = useState(false);
  const [actualSession, setActualSession] = useState('');

  const frame = useRef<H5FrameHandle>(null);
  const lastLiveRun = useRef('');
  const actualRef = useRef(actualSession);
  actualRef.current = actualSession;

  const sid = query.get('session') ?? '';
  const selectedRun = query.get('run') ?? '';
  const restoreDesired = useRef(sid);

  useEffect(() => {
    actualRef.current = '';
    setActualSession('');
    setConnected(false);
    lastLiveRun.current = '';
    restoreDesired.current = sid;
  }, [id]);

  const history = useQuery({
    queryKey: ['experience-preview-sessions', id],
    queryFn: () => service.previewSessions(id),
    enabled: !!id && caps.preview,
    retry: false,
    staleTime: 30000,
  });

  const session = useQuery({
    queryKey: ['experience-preview-session', id, actualSession],
    queryFn: () => service.previewSession(id, actualSession),
    enabled: !!id && editId === id && !!actualSession && connected,
    retry: false,
  });

  const guard = useNavigationGuard(
    dirty ||
      (createOpen &&
        Boolean(
          createValue.name || createValue.homeId || createValue.applicationId
        )) ||
      saveUnknown ||
      publishUnknown ||
      createUnknown
  );

  const refresh = () => {
    void history.refetch();
    if (actualRef.current) void session.refetch();
  };

  const accept = async (value: ExperienceDetail) => {
    setDraft(value.draft);
    client.setQueryData(['experience', value.experience.id], value);
    await client.invalidateQueries({ queryKey: ['experiences'] });
  };

  const create = async () => {
    if (creating) return;
    try {
      const body =
        createUnknown && createAttempt.current
          ? createAttempt.current.body
          : service.validateExperienceDraft({
              ...createValue,
              name: createValue.name.trim(),
            });
      if (
        !createAttempt.current ||
        JSON.stringify(createAttempt.current.body) !== JSON.stringify(body)
      ) {
        createAttempt.current = { body, key: clientUuid() };
      }
      setCreating(true);
      setCreateError('');
      const value = await service.createExperience(
        body,
        createAttempt.current.key
      );
      await accept(value);
      setCreateUnknown(false);
      createAttempt.current = null;
      setCreateOpen(false);
      setCreateValue(empty);
      navigate({ experience: value.experience.id, session: null, run: null }, true);
    } catch (cause) {
      setCreateError(errorText(cause));
      setCreateUnknown(service.uncertainRequest(cause));
    } finally {
      setCreating(false);
    }
  };

  const save = async (): Promise<ExperienceDetail | null> => {
    if (!id || !draft || saving) return null;
    setSaving(true);
    setError('');
    setNotice('');
    try {
      const current =
        saveUnknown && saveAttempt.current ? saveAttempt.current.body : draft;
      const body = {
        ...service.validateExperienceDraft({
          name: current.name.trim(),
          homeId: current.homeId,
          applicationId: current.applicationId,
        }),
        revision: current.revision,
      };
      if (
        !saveAttempt.current ||
        JSON.stringify(saveAttempt.current.body) !== JSON.stringify(body)
      ) {
        saveAttempt.current = { body, key: clientUuid() };
      }
      const value = await service.saveExperience(
        id,
        body,
        saveAttempt.current.key
      );
      await accept(value);
      setSaveUnknown(false);
      saveAttempt.current = null;
      setNotice('草稿已保存');
      return value;
    } catch (cause) {
      setError(errorText(cause));
      setSaveUnknown(service.uncertainRequest(cause));
      return null;
    } finally {
      setSaving(false);
    }
  };

  const publish = async (settings: PublishSettings) => {
    if (!detail.data || saving) return;
    setSaving(true);
    setError('');
    setNotice('');
    try {
      const body =
        publishUnknown && publishAttempt.current
          ? publishAttempt.current.body
          : { revision: detail.data.draft.revision, settings };
      if (
        !publishAttempt.current ||
        JSON.stringify(publishAttempt.current.body) !== JSON.stringify(body)
      ) {
        publishAttempt.current = { body, key: clientUuid() };
      }
      const value = await service.publishExperience(
        id,
        body.revision,
        body.settings,
        publishAttempt.current.key
      );
      await accept(value);
      setPublishUnknown(false);
      publishAttempt.current = null;
      setNotice(`已发布 v${value.publication?.version ?? '—'}`);
    } catch (cause) {
      setError(errorText(cause));
      setPublishUnknown(service.uncertainRequest(cause));
    } finally {
      setSaving(false);
    }
  };

  const offline = async () => {
    if (!detail.data || saving) return;
    setSaving(true);
    setError('');
    try {
      if (
        !offlineAttempt.current ||
        offlineAttempt.current.body !== detail.data.draft.revision
      ) {
        offlineAttempt.current = {
          body: detail.data.draft.revision,
          key: clientUuid(),
        };
      }
      const value = await service.unpublishExperience(
        id,
        offlineAttempt.current.body,
        offlineAttempt.current.key
      );
      await accept(value);
      offlineAttempt.current = null;
      setUnpublishOpen(false);
      setNotice('体验已下线');
    } catch (cause) {
      setError(errorText(cause));
    } finally {
      setSaving(false);
    }
  };

  const ticket = useCallback(
    (nonce: string, audience: string, signal: AbortSignal) => {
      const current = client.getQueryData<ExperienceDetail>(['experience', id]);
      if (!current) throw new Error('请先保存体验配置。');
      return service.previewTicket(
        id,
        current.draft.revision,
        nonce,
        audience,
        clientUuid(),
        signal
      );
    },
    [id, client]
  );

  let href = '';
  let previewReason = '';
  try {
    if (id && caps.preview && import.meta.env.VITE_STUDIO_H5_URL) {
      href = previewUrl(
        import.meta.env.VITE_STUDIO_H5_URL,
        id,
        typeof window === 'undefined'
          ? 'http://127.0.0.1:5180'
          : window.location.origin
      );
    } else {
      previewReason = !import.meta.env.VITE_STUDIO_H5_URL
        ? 'H5 服务尚未配置'
        : '当前体验预览暂不可用';
    }
  } catch (cause) {
    previewReason = errorText(cause);
  }

  const sync = (sessionId: string | null, runId?: string | null) => {
    const next = params();
    if (sessionId) next.set('session', sessionId);
    else next.delete('session');
    if (runId) next.set('run', runId);
    else next.delete('run');
    commitStudioLocation('/experience?' + next, true);
  };

  const noticeFromH5 = (value: H5Notice) => {
    if (value.type === 'agent-studio.h5.session-changed') {
      if (value.sessionId === null && restoreDesired.current && !actualRef.current)
        return;
      if (value.sessionId === restoreDesired.current) restoreDesired.current = '';
      if (actualRef.current === (value.sessionId ?? '')) return;
      actualRef.current = value.sessionId ?? '';
      setActualSession(actualRef.current);
      lastLiveRun.current = '';
      sync(value.sessionId);
      void client.invalidateQueries({
        queryKey: ['experience-preview-sessions', id],
      });
    }
    if (value.type === 'agent-studio.h5.run-changed') {
      const changed = lastLiveRun.current !== value.runId;
      actualRef.current = value.sessionId;
      setActualSession(value.sessionId);
      if (
        changed &&
        (!restoreDesired.current || restoreDesired.current === value.sessionId)
      ) {
        lastLiveRun.current = value.runId ?? '';
        sync(value.sessionId, value.runId);
      }
      void client.invalidateQueries({
        queryKey: ['experience-preview-session', id, value.sessionId],
      });
      void client.invalidateQueries({
        queryKey: ['experience-preview-sessions', id],
      });
    }
  };

  useEffect(() => {
    if (!connected || !sid || sid === actualRef.current) return;
    restoreDesired.current = sid;
    let alive = true;
    setSwitching(true);
    frame.current
      ?.command('select-session', sid)
      .catch((cause) => {
        if (alive) {
          restoreDesired.current = '';
          sync(actualRef.current || null);
          setError(errorText(cause));
        }
      })
      .finally(() => {
        if (alive) setSwitching(false);
      });
    return () => {
      alive = false;
    };
  }, [connected, id, sid]);

  const selectSession = async (value: string) => {
    if (switching) return;
    restoreDesired.current = value;
    setError('');
    setSwitching(true);
    try {
      if (!frame.current) throw new Error('预览连接尚未就绪');
      await frame.current.command('select-session', value);
    } catch (cause) {
      restoreDesired.current = '';
      sync(actualRef.current || null);
      setError(errorText(cause));
    } finally {
      setSwitching(false);
    }
  };

  const beginNew = async () => {
    if (switching || !connected) return;
    restoreDesired.current = '';
    setError('');
    setSwitching(true);
    try {
      await frame.current!.command('new-session');
      frame.current!.reconnect();
    } catch (cause) {
      setError(errorText(cause));
    } finally {
      setSwitching(false);
    }
  };

  const runs = session.data?.runs ?? [];
  const presentation = session.data?.presentation;
  const binding: PreviewBinding | undefined = presentation
    ? {
        homeId: presentation.homeId,
        homeName: presentation.document.name,
        applicationId:
          presentation.applicationId || presentation.document.applicationId || '',
        homeVersionId: presentation.versionId,
        applicationVersionId: runs[0]?.configurationVersion,
      }
    : undefined;

  const pickHome = (target: 'draft' | 'create') => {
    setHomeFor(target);
    setHomeOpen(true);
  };

  if (legacyHome && !id) {
    return <LegacyH5Experience onHref={onHref} />;
  }

  return (
    <div className="ex-root">
      <div className="ex-list-host" hidden={!!id}>
        <ExperienceList
          items={list.data?.items ?? []}
          total={list.data?.total ?? 0}
          page={page}
          search={searchInput}
          homes={homeChoices}
          agents={agentChoices}
          loading={list.isPending}
          error={list.error ? errorText(list.error) : undefined}
          onSearch={setSearchInput}
          onPage={(value) => navigate({ page: String(value) })}
          onOpen={(value) =>
            navigate({ experience: value, session: null, run: null })
          }
          onCreate={() => setCreateOpen(true)}
          onManageHomes={() => onHref('/mobile-home')}
          createAllowed={caps.create}
          onRefresh={() => void list.refetch()}
        />
      </div>

      {id &&
        (detail.isPending ? (
          <div className="ex-state ex-detail-state" role="status">
            <span>正在读取体验配置…</span>
          </div>
        ) : detail.error ? (
          <div className="ex-state ex-detail-state" role="alert">
            <ErrorMessage message={errorText(detail.error)} />
            <div className="ex-state-actions">
              <Button onClick={() => void detail.refetch()}>
                <RefreshCw />
                重新读取
              </Button>
              <Button
                onClick={() =>
                  navigate({ experience: null, session: null, run: null })
                }
              >
                返回体验列表
              </Button>
            </div>
          </div>
        ) : detail.data && draft && editId === id ? (
          <ExperienceWorkspace
            detail={detail.data}
            draft={draft}
            homes={homeChoices}
            agents={agentChoices}
            dirty={dirty}
            saving={saving}
            locked={saveUnknown || publishUnknown}
            uncertainSave={saveUnknown}
            error={
              error ||
              previewReason ||
              (saveUnknown ? '保存结果尚未确认，请使用原提交核对。' : '')
            }
            notice={notice}
            historyOpen={historyOpen}
            onHistoryOpen={setHistoryOpen}
            sessions={history.data?.items ?? []}
            sessionsLoading={caps.preview && history.isPending}
            sessionsError={
              history.error ? errorText(history.error) : undefined
            }
            sessionId={actualSession}
            runs={runs}
            runId={selectedRun}
            onRun={(value) => sync(actualSession, value)}
            onChange={(value) => {
              if (!saving && !saveUnknown && !publishUnknown) setDraft(value);
            }}
            onSave={() => void save()}
            onBack={() =>
              navigate({ experience: null, session: null, run: null })
            }
            onPublish={() => setPublishOpen(true)}
            onHome={() => pickHome('draft')}
            onManageHomes={() => onHref('/mobile-home')}
            onNewSession={() =>
              dirty ? setNewConfirm(true) : void beginNew()
            }
            onSelectSession={(value) => void selectSession(value)}
            onRefresh={refresh}
            onReconnect={() => frame.current?.reconnect()}
            commandPending={switching}
            previewBinding={binding}
            previewReady={connected}
            previewReason={previewReason}
            phone={
              <H5Frame
                ref={frame}
                href={href}
                reason={previewReason}
                ticket={ticket}
                onConnected={setConnected}
                onNotice={noticeFromH5}
                onError={setError}
              />
            }
            onOpenH5={() => {
              if (dirty) {
                setError('请先保存配置，再在浏览器打开新的预览。');
              } else {
                frame.current?.open();
              }
            }}
            onDebug={(run) =>
              onHref(
                '/observability/debug?' +
                  new URLSearchParams({
                    experience: id,
                    application: run.applicationId,
                    session: run.sessionId,
                    run: run.id,
                  })
              )
            }
          />
        ) : null)}

      <CreateExperienceDialog
        open={createOpen}
        homes={homeChoices}
        agents={agentChoices}
        value={createValue}
        onChange={setCreateValue}
        onHome={() => pickHome('create')}
        onSubmit={() => void create()}
        onClose={() => {
          setCreateOpen(false);
          setCreateValue(empty);
          setCreateError('');
          createAttempt.current = null;
        }}
        busy={creating}
        error={createError}
        unknown={createUnknown}
      />

      <HomePicker
        open={homeOpen}
        homes={homeChoices}
        selectedId={
          homeFor === 'create' ? createValue.homeId : (draft?.homeId ?? '')
        }
        loading={homes.isPending}
        error={homes.error ? errorText(homes.error) : undefined}
        onSelect={(value) =>
          homeFor === 'create'
            ? setCreateValue((previous) => ({ ...previous, homeId: value }))
            : setDraft((previous) =>
                previous ? { ...previous, homeId: value } : previous
              )
        }
        onClose={() => setHomeOpen(false)}
        onManage={() => onHref('/mobile-home')}
        onRetry={() => void homes.refetch()}
      />

      {detail.data && (
        <PublishDialog
          open={publishOpen}
          detail={detail.data}
          capabilities={caps}
          busy={saving}
          error={error}
          notice={notice}
          unknown={publishUnknown}
          dirty={dirty}
          onClose={() => setPublishOpen(false)}
          onPublish={(settings) => void publish(settings)}
          onOffline={() => setUnpublishOpen(true)}
        />
      )}

      <Dialog
        open={unpublishOpen}
        onOpenChange={(value) => {
          if (!saving) setUnpublishOpen(value);
        }}
      >
        <DialogContent className="studio-confirm-dialog">
          <DialogTitle>下线当前体验？</DialogTitle>
          <DialogDescription>
            对外入口将停止服务，历史会话和发布记录继续保留。
          </DialogDescription>
          <ErrorMessage message={error} />
          <div className="dialog-actions">
            <Button disabled={saving} onClick={() => setUnpublishOpen(false)}>
              取消
            </Button>
            <Button
              disabled={saving}
              variant="default"
              onClick={() => void offline()}
            >
              确认下线
            </Button>
          </div>
        </DialogContent>
      </Dialog>

      <Dialog open={newConfirm} onOpenChange={setNewConfirm}>
        <DialogContent className="studio-confirm-dialog">
          <DialogTitle>保存配置并新建预览对话？</DialogTitle>
          <DialogDescription>
            新对话将使用保存后的首页与智能体，已有会话和运行记录保持原版本。
          </DialogDescription>
          <ErrorMessage message={error} />
          <div className="dialog-actions">
            <Button disabled={saving} onClick={() => setNewConfirm(false)}>
              取消
            </Button>
            <Button
              variant="default"
              disabled={saving}
              onClick={() =>
                void save().then((value) => {
                  if (value) {
                    setNewConfirm(false);
                    void beginNew();
                  }
                })
              }
            >
              保存并新对话
            </Button>
          </div>
        </DialogContent>
      </Dialog>

      {guard}
    </div>
  );
}
