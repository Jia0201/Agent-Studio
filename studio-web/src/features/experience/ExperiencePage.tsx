import { useCallback, useEffect, useRef, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import {
  Button,
  Dialog,
  DialogContent,
  DialogDescription,
  DialogTitle,
  ErrorMessage,
  StudioQueryError,
} from '@/shared/ui';
import { usePreviewSession } from './hooks/usePreviewSession';
import { api, errorText } from '@/shared/api/client';
import { clientUuid } from '@/shared/lib/uuid';
import { commitStudioLocation } from '@/router';
import { directoryScope } from './api/directory';
import { usePreviewHistory } from './hooks/usePreviewHistory';
import { homeList } from './api/mobileHomeQueries';
import { useDirectoryLocation, usePageBounds } from './hooks/useDirectoryLocation';
import { LegacyH5Experience } from './LegacyH5Experience';
import { useNavigationGuard } from '@/features/studio/useNavigationGuard';
import { ExperienceList } from './ExperienceList';
import { PreviewLoading } from './ExperienceLoading';
import { ExperienceWorkspace } from './ExperienceWorkspace';
import { HomePicker } from './HomePicker';
import {
  CreateExperienceDialog,
  type CreateExperienceInput,
} from './CreateDialog';
import { PublishDialog } from './PublishDialog';
import { H5Frame, previewUrl } from './H5Frame';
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
import './styles/experience-motion.css';

const empty: CreateExperienceInput = { name: '', homeId: '', applicationId: '' };
type Attempt<T> = { body: T; key: string };

export function ExperiencePage({
  onHref = commitStudioLocation,
}: {
  onHref?: (href: string) => void;
}) {
  const client = useQueryClient();
  const [userId, workspaceId] = directoryScope(client);
  const directory = useDirectoryLocation('P17', onHref);
  const { query, navigate, search, status, page, pageSize } = directory;
  const id = query.get('experience') ?? '';
  const scope = JSON.stringify([userId, workspaceId, id]);
  const legacyHome = query.get('home') ?? '';
  const filters = { search, status, page, pageSize };
  const list = useQuery({
    queryKey: ['experiences', ...directoryScope(client), filters],
    queryFn: ({ signal }) => service.listExperiences(filters, signal),
    enabled: !legacyHome,
    staleTime: 30000,
    retry: false,
  });
  usePageBounds(directory, !id && !legacyHome ? list.data?.total : undefined);
  const caps = list.data?.capabilities ?? unavailableCapabilities;

  const [createOpen, setCreateOpen] = useState(false);
  const homes = useQuery(homeList(client));
  const agents = useQuery({
    queryKey: ['studio-gallery', userId, workspaceId],
    enabled: Boolean(id) || createOpen,
    queryFn: ({ signal }) =>
      api<{ items: Omit<AgentChoice, 'available'>[] }>('/studio/gallery', { signal }),
    staleTime: 30000,
  });

  const homeChoices: HomeChoice[] = (homes.data?.items ?? []).map((item) => ({
    ...item,
    available: Boolean(item.publishedVersionId),
  }));
  const agentChoices: AgentChoice[] = (agents.data?.items ?? []).map(
    (item) => ({ ...item, available: true })
  );
  const retryAgents = agents.isError && !agents.data ? () => void agents.refetch() : undefined;

  const detail = useQuery({
    queryKey: ['experience', userId, workspaceId, id],
    queryFn: ({ signal }) => service.getExperience(id, signal),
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
    if (editId !== scope || !dirtyRef.current) {
      setDraft(detail.data.draft);
      setEditId(scope);
    }
  }, [detail.data, scope, editId]);

  useEffect(() => {
    setError('');
    setNotice('');
    setSaveUnknown(false);
    setPublishUnknown(false);
  }, [scope]);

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
  const [newConfirm, setNewConfirm] = useState(false);
  const { history, refreshHistory } = usePreviewHistory(id, caps.preview, list.isPending, historyOpen);
  const preview = usePreviewSession({
    id, desired: query.get('session') ?? '', enabled: editId === scope && caps.preview,
    onCreated: refreshHistory, onError: setError,
  });
  const { frame, beginNew } = preview;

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

  const accept = async (value: ExperienceDetail) => {
    setDraft(value.draft);
    client.setQueryData(['experience', userId, workspaceId, value.experience.id], value);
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

  const previewAccess = useCallback(
    async (audience: string, signal: AbortSignal) => {
      const current = client.getQueryData<ExperienceDetail>(['experience', userId, workspaceId, id]);
      if (!current) throw new Error('请先保存体验配置。');
      const result = await service.previewAccess(
        id,
        current.draft.revision,
        audience,
        clientUuid(),
        signal
      );
      return { access: result, revision: current.draft.revision };
    },
    [id, client, userId, workspaceId]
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
          pageSize={pageSize}
          status={status}
          search={directory.input}
          homes={homeChoices}
          homesPending={homes.isPending}
          loading={list.isPending}
          refreshing={list.isFetching}
          error={list.error ? errorText(list.error) : undefined}
          onSearch={directory.setInput}
          onStatus={directory.onStatus}
          onClear={directory.clearFilters}
          onPage={directory.onPage}
          onPageSize={directory.onPageSize}
          onOpen={(value) =>
            navigate({ experience: value, session: null, run: null })
          }
          onCreate={() => setCreateOpen(true)}
          onManageHomes={() => onHref('/mobile-home')}
          createAllowed={caps.create}
          onRefresh={() => list.refetch()}
        />
      </div>

      {id &&
        (detail.isPending || list.isPending ? (
          <PreviewLoading historyOpen={historyOpen} />
        ) : detail.error || (list.error && !list.data) ? (
          <StudioQueryError
            error={detail.error ?? list.error}
            retry={() => detail.error ? detail.refetch() : list.refetch()}
            busy={detail.isFetching || list.isFetching}
          >
            <Button onClick={() => navigate({ experience: null, session: null, run: null })}>
              返回体验列表
            </Button>
          </StudioQueryError>
        ) : detail.data && draft && editId === scope ? (
          <ExperienceWorkspace
            detail={detail.data}
            draft={draft}
            homes={homeChoices}
            agents={agentChoices}
            agentsPending={agents.isPending}
            retryAgents={retryAgents}
            dirty={dirty}
            saving={saving}
            locked={saveUnknown || publishUnknown}
            uncertainSave={saveUnknown}
            error={
              error ||
              (saveUnknown ? '保存结果尚未确认，请使用原提交核对。' : '')
            }
            notice={notice}
            historyOpen={historyOpen}
            onHistoryOpen={setHistoryOpen}
            history={history}
            executionLoading={preview.loading}
            executionStatus={preview.status}
            executionError={preview.error}
            sessionId={preview.sessionId}
            runs={preview.runs}
            runId={query.get('run') ?? ''}
            onRun={preview.selectRun}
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
              dirty ? setNewConfirm(true) : void beginNew(draft.revision)
            }
            onSelectSession={preview.selectSession}
            onRefresh={preview.retry}
            commandPending={preview.switching}
            previewBinding={preview.binding}
            previewReady={preview.connected}
            phone={
              <H5Frame
                ref={frame}
                href={href}
                reason={previewReason}
                previewAccess={previewAccess}
                onConnected={preview.onConnected}
                onNotice={preview.onNotice}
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
                    ...(run.traceId ? { trace: run.traceId } : { run: run.id }),
                  })
              )
            }
          />
        ) : <PreviewLoading historyOpen={historyOpen} />)}

      <CreateExperienceDialog
        open={createOpen}
        homes={homeChoices}
        agents={agentChoices}
        agentsPending={agents.isPending}
        retryAgents={retryAgents}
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
            同一应用的下一轮对话将使用最新保存的配置。更换应用或首页后，请新建对话。历史记录保留原版本。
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
                    void beginNew(value.draft.revision);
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
