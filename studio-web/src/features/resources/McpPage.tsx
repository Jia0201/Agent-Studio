import { useEffect, useRef, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import type {
  McpJson,
  McpOutputCandidate,
  McpSchema,
  McpWorkspaceConfiguration,
  McpWorkspaceDetail,
  McpWorkspaceTestReceipt,
  McpWorkspaceVersion,
} from '@agent-studio/contracts/mcp/workspace';
import {
  Button,
  Dialog,
  DialogContent,
  DialogDescription,
  DialogTitle,
  ErrorMessage,
  StudioQueryError,
} from '@/shared/ui';
import { ApiError, downloadJson, errorText } from '@/shared/api/client';
import { clientUuid } from '@/shared/lib/uuid';
import { useNavigationGuard } from '@/features/studio/useNavigationGuard';
import { McpDirectory } from './McpDirectory';
import './styles/resources.css';
import './styles/mcp.css';
import { useResourceLocation } from './lib/useResourceLocation';
import { McpWorkspaceView } from './McpWorkspaceView';
import * as service from './api/mcpApi';

type ErrorArea = 'workspace' | 'discover' | 'debug';

type Mutation = {
  key: string;
  run: (key: string) => Promise<unknown>;
  after: (value: unknown) => Promise<void>;
  label?: string;
  area?: ErrorArea;
  readOnlyAction?: boolean;
};

type UnconfirmedTest = {
  key: string;
  tool: string;
  revision: string;
  digest: string;
  operationId?: string;
};

const uncertain = (cause: unknown) =>
  !(cause instanceof ApiError) ||
  cause.status >= 500 ||
  cause.status === 408 ||
  /UNKNOWN|UNCERTAIN/.test(cause.code ?? '');

export function McpPage() {
  const busyRef = useRef(false);
  const [busyLabel, setBusyLabel] = useState('');
  const route = useResourceLocation();
  const client = useQueryClient();
  const isNew = route.id === 'new';
  const debugging = !!route.id && !isNew && route.query.get('view') === 'debug';

  const detail = useQuery({
    queryKey: ['mcp-workspace', route.id],
    queryFn: () => service.getMcp(route.id),
    enabled: !!route.id && !isNew,
    retry: false,
  });

  const [configuration, setConfiguration] = useState<McpWorkspaceConfiguration | null>(null);
  const [sourceId, setSourceId] = useState('');
  const [busy, setBusy] = useState(false);
  const [unknown, setUnknown] = useState(false);
  const [error, setError] = useState('');
  const [errorArea, setErrorArea] = useState<ErrorArea>('workspace');
  const [message, setMessage] = useState('');
  const [selected, setSelected] = useState('');
  const [receipt, setReceipt] = useState<McpWorkspaceTestReceipt | null>(null);
  const [unconfirmed, setUnconfirmed] = useState<UnconfirmedTest | null>(null);
  const [candidate, setCandidate] = useState<McpOutputCandidate | null>(null);
  const [versionsOpen, setVersionsOpen] = useState(false);
  const [publishOpen, setPublishOpen] = useState(false);
  const [readOnly, setReadOnly] = useState(false);
  const [historical, setHistorical] = useState<McpWorkspaceVersion | null>(null);
  const [configurationError, setConfigurationError] = useState('');

  const keepAfterCreate = useRef('');
  const mutation = useRef<Mutation | null>(null);
  const test = useRef<UnconfirmedTest | null>(null);
  const dirty =
    !!configuration &&
    (isNew ||
      (!!detail.data &&
        JSON.stringify(configuration) !== JSON.stringify(detail.data.draft.configuration)));
  const dirtyRef = useRef(dirty);
  dirtyRef.current = dirty;

  const setWorking = (value: boolean) => {
    busyRef.current = value;
    setBusy(value);
  };

  const guard = useNavigationGuard(dirty || unknown || !!unconfirmed || !!configurationError);

  useEffect(() => {
    if (keepAfterCreate.current === route.id) {
      keepAfterCreate.current = '';
      return;
    }
    setConfiguration(isNew ? { name: '', sourceType: 'remote_mcp', tools: [] } : null);
    setSourceId(isNew ? 'new' : '');
    setSelected('');
    setReceipt(null);
    setUnconfirmed(null);
    test.current = null;
    setUnknown(false);
    mutation.current = null;
    setError('');
    setErrorArea('workspace');
    setMessage('');
    setCandidate(null);
    setReadOnly(false);
    setHistorical(null);
    setConfigurationError('');
  }, [route.id]);

  useEffect(() => {
    if (detail.data && (sourceId !== route.id || !dirtyRef.current)) {
      setConfiguration(detail.data.draft.configuration);
      setSourceId(route.id);
    }
  }, [detail.data, route.id]);

  // Auto-select the first enabled (or first available) tool so the detail view opens ready to inspect & debug.
  useEffect(() => {
    if (!configuration) return;
    const activeCatalog = historical ? historical.catalog : detail.data?.catalog;
    const activeConfiguration = historical?.configuration ?? configuration;
    const available =
      activeConfiguration.sourceType === 'remote_mcp'
        ? (activeCatalog?.tools ?? [])
        : activeConfiguration.tools;
    if (available.some(tool => tool.name === selected)) return;
    const preferred =
      available.find((t) => activeConfiguration.tools.some((cfg) => cfg.name === t.name && cfg.enabled)) ??
      available[0];
    setSelected(preferred?.name ?? '');
  }, [configuration, detail.data?.catalog, historical, selected]);

  const calls = useQuery({
    queryKey: ['mcp-workspace-tests', route.id],
    queryFn: () => service.testHistory(route.id),
    enabled: debugging && !!detail.data?.capabilities.test,
    retry: false,
    staleTime: 30000,
  });

  const credentials = useQuery({
    queryKey: ['mcp-credentials'],
    queryFn: service.mcpCredentials,
    enabled: !!route.id,
    staleTime: 30000,
    retry: false,
  });

  const versions = useQuery({
    queryKey: ['mcp-workspace-versions', route.id],
    queryFn: () => service.mcpVersions(route.id),
    enabled: versionsOpen && !!route.id && !isNew,
    retry: false,
  });

  const refresh = async (id = route.id) => {
    const value = await client.fetchQuery({
      queryKey: ['mcp-workspace', id],
      queryFn: () => service.getMcp(id),
      staleTime: 0,
    });
    setConfiguration(value.draft.configuration);
    setSourceId(id);
    await client.invalidateQueries({ queryKey: ['mcp-workspaces'] });
    return value;
  };

  const runMutation = async (task: Mutation) => {
    if (busyRef.current) return;
    mutation.current = task.readOnlyAction ? null : task;
    setBusyLabel(task.label ?? '保存草稿');
    setWorking(true);
    setError('');
    setErrorArea(task.area ?? 'workspace');
    setMessage('');
    let value: unknown;
    try {
      value = await task.run(task.key);
    } catch (cause) {
      setError(errorText(cause));
      setErrorArea(task.area ?? 'workspace');
      const isUncertain = !task.readOnlyAction && uncertain(cause);
      setUnknown(isUncertain);
      if (!isUncertain) mutation.current = null;
      setWorking(false);
      return;
    }
    setUnknown(false);
    mutation.current = null;
    try {
      await task.after(value);
    } catch (cause) {
      setError('操作已完成，重新读取失败：' + errorText(cause));
      setErrorArea(task.area ?? 'workspace');
    } finally {
      setWorking(false);
    }
  };

  const save = () => {
    if (configurationError) return;
    if (unknown && mutation.current) {
      void runMutation(mutation.current);
      return;
    }
    if (!isNew && !detail.data) {
      setError('请先重新读取当前草稿再保存');
      setErrorArea('workspace');
      void detail.refetch();
      return;
    }
    if (!configuration?.name.trim()) {
      setError('请填写 MCP 名称');
      setErrorArea('workspace');
      return;
    }
    const body = structuredClone({ ...configuration, name: configuration.name.trim() });
    const id = isNew ? '' : route.id;
    const revision = detail.data?.draft.revision ?? '0';
    void runMutation({
      key: clientUuid(),
      area: 'workspace',
      run: (key) => service.saveMcp(id, body, revision, key),
      after: async (value) => {
        const saved = value as McpWorkspaceDetail;
        if (!saved.workspace?.id) {
          throw new Error('新草稿响应缺少标识，请保留输入并核对服务版本');
        }
        if (!id) {
          setSourceId(saved.workspace.id);
          keepAfterCreate.current = saved.workspace.id;
          route.change({ resource: saved.workspace.id }, true);
        }
        await refresh(saved.workspace.id);
        setMessage('草稿已保存');
      },
    });
  };

  const discover = () => {
    if (!detail.data || dirty) return;
    const revision = detail.data.draft.revision;
    void runMutation({
      label: '连接并读取工具',
      area: 'discover',
      readOnlyAction: true,
      key: clientUuid(),
      run: (key) => service.discoverMcp(route.id, revision, key),
      after: async () => {
        const value = await refresh();
        // The configuration view shows the actual connection outcome next to its action.
        setMessage(value.workspace.connection.status === 'connected' ? '工具目录已更新' : '');
      },
    });
  };

  const resetUnknownTest = () => {
    test.current = null;
    setUnconfirmed(null);
    if (errorArea === 'debug') setError('');
  };

  const acceptReceipt = (value: McpWorkspaceTestReceipt) => {
    setReceipt(value);
    if (
      test.current &&
      (test.current.operationId === value.operationId ||
        (!test.current.operationId && test.current.tool === value.tool))
    ) {
      if (value.state !== 'unknown') {
        test.current = null;
        setUnconfirmed(null);
        if (errorArea === 'debug') setError('');
      } else {
        test.current = { ...test.current, operationId: value.operationId };
        setUnconfirmed(test.current);
      }
    }
    void client.invalidateQueries({ queryKey: ['mcp-workspace-tests', route.id] });
  };

  const send = async (args: Record<string, McpJson>) => {
    if (!detail.data || dirty || busyRef.current || unconfirmed) return;
    const snapshot: UnconfirmedTest = {
      key: clientUuid(),
      tool: selected,
      revision: detail.data.draft.revision,
      digest: detail.data.draft.configurationDigest,
    };
    test.current = snapshot;
    setReceipt(null);
    setBusyLabel('调用工具');
    setWorking(true);
    setError('');
    setErrorArea('debug');
    setMessage('');
    try {
      const value = await service.testMcp(
        route.id,
        snapshot.revision,
        snapshot.tool,
        structuredClone(args),
        snapshot.key,
      );
      acceptReceipt(value);
    } catch (cause) {
      setError(errorText(cause));
      setErrorArea('debug');
      if (uncertain(cause)) {
        const operationId =
          cause instanceof ApiError && typeof cause.details?.operationId === 'string'
            ? cause.details.operationId
            : undefined;
        test.current = { ...snapshot, operationId };
        setUnconfirmed(test.current);
        setReceipt(
          operationId
            ? {
                operationId,
                state: 'unknown',
                tool: snapshot.tool,
                configurationRevision: snapshot.revision,
                configurationDigest: snapshot.digest,
                outdated: false,
              }
            : null,
        );
      } else {
        test.current = null;
        setUnconfirmed(null);
      }
    } finally {
      setWorking(false);
    }
  };

  const readOperation = async (operationId: string) => {
    if (busyRef.current) return;
    setBusyLabel('读取调用记录');
    setWorking(true);
    setError('');
    setErrorArea('debug');
    try {
      acceptReceipt(await service.readTest(route.id, operationId));
    } catch (cause) {
      setError(errorText(cause));
      setErrorArea('debug');
    } finally {
      setWorking(false);
    }
  };

  const reconcile = async () => {
    if (!unconfirmed || busyRef.current) return;
    setBusyLabel('核对原请求');
    if (unconfirmed.operationId) {
      await readOperation(unconfirmed.operationId);
      return;
    }
    setWorking(true);
    setError('');
    setErrorArea('debug');
    try {
      acceptReceipt(await service.reconcileTest(route.id, unconfirmed.key));
    } catch (cause) {
      setError(errorText(cause) + '；不会重新派发工具。');
      setErrorArea('debug');
    } finally {
      setWorking(false);
    }
  };

  const example = () => {
    if (!detail.data || !receipt || dirty) return;
    const revision = detail.data.draft.revision;
    const operationId = receipt.operationId;
    void runMutation({
      label: '保存返回示例',
      area: 'debug',
      key: clientUuid(),
      run: (key) => service.saveExample(route.id, revision, operationId, key),
      after: async () => {
        setMessage('返回示例已保存');
      },
    });
  };

  const generate = () => {
    if (!detail.data || !receipt || dirty) return;
    const revision = detail.data.draft.revision;
    const operationId = receipt.operationId;
    void runMutation({
      label: '生成出参候选',
      area: 'debug',
      key: clientUuid(),
      run: (key) => service.generateOutput(route.id, revision, operationId, key),
      after: async (value) => {
        setCandidate(value as McpOutputCandidate);
      },
    });
  };

  const applyCandidate = (schema: McpSchema) => {
    if (!detail.data || !candidate || dirty) return;
    const revision = detail.data.draft.revision;
    const candidateId = candidate.id;
    const body = structuredClone(schema);
    void runMutation({
      label: '应用出参结构',
      area: 'workspace',
      key: clientUuid(),
      run: (key) => service.applyOutput(route.id, revision, candidateId, body, key),
      after: async () => {
        await refresh();
        setCandidate(null);
        setMessage('出参结构已保存到草稿');
      },
    });
  };

  const publish = () => {
    if (!detail.data || dirty) return;
    const revision = detail.data.draft.revision;
    void runMutation({
      label: '发布版本',
      area: 'workspace',
      key: clientUuid(),
      run: (key) => service.publishMcp(route.id, revision, key),
      after: async () => {
        await refresh();
        setPublishOpen(false);
        setMessage('版本已发布');
        void client.invalidateQueries({ queryKey: ['agent-resources'] });
        void versions.refetch();
      },
    });
  };

  const exportConfiguration = async () => {
    if (!configuration || isNew || busyRef.current) return;
    setBusyLabel('导出配置');
    setWorking(true);
    setError('');
    setErrorArea('workspace');
    try {
      downloadJson(`${configuration.name || 'mcp'}.json`, await service.exportMcp(route.id));
    } catch (cause) {
      setError(errorText(cause));
      setErrorArea('workspace');
    } finally {
      setWorking(false);
    }
  };

  const openVersion = async (version: string) => {
    if (dirty || busyRef.current || unknown || unconfirmed) return;
    setBusyLabel('读取历史版本');
    setWorking(true);
    setError('');
    setErrorArea('workspace');
    try {
      setHistorical(await service.mcpVersion(route.id, version));
      setVersionsOpen(false);
      setSelected('');
    } catch (cause) {
      setError(errorText(cause));
      setErrorArea('workspace');
    } finally {
      setWorking(false);
    }
  };

  return (
    <div className="mcp-page">
      <div hidden={!!route.id} className="mcp-directory-host">
        <McpDirectory route={route} />
      </div>

      {route.id &&
        (configuration && (isNew || sourceId === route.id) ? (
          <McpWorkspaceView
            debugging={debugging}
            onDebugChange={open => route.change({ view: open ? 'debug' : null }, true)}
            configuration={historical?.configuration ?? configuration}
            historicalVersion={historical?.version}
            onInvalidConfiguration={setConfigurationError}
            credentials={credentials.data?.items ?? []}
            detail={isNew ? undefined : detail.data}
            onChange={(value) => {
              if (!busy && !unknown) {
                setConfiguration(value);
                setMessage('');
              }
            }}
            catalog={historical ? historical.catalog ?? null : detail.data?.catalog ?? null}
            selected={selected}
            onSelect={name => {
              if (name !== selected) {
                setReceipt(null);
                if (errorArea === 'debug') setError('');
              }
              setSelected(name);
            }}
            onBack={() => (historical ? setHistorical(null) : route.change({ resource: null, view: null }))}
            onSave={save}
            onDiscover={discover}
            onTest={(args) => void send(args)}
            onResetUnknownTest={resetUnknownTest}
            onReconcileUnconfirmed={() => void reconcile()}
            hasUnconfirmedKey={!!unconfirmed && !unconfirmed.operationId}
            onExample={example}
            onGenerate={generate}
            onCandidateApply={applyCandidate}
            onCandidateClose={() => setCandidate(null)}
            onVersions={() => setVersionsOpen(true)}
            onExport={() => void exportConfiguration()}
            onPublish={() => setPublishOpen(true)}
            busy={busy}
            busyLabel={busyLabel}
            dirty={dirty}
            unknown={unknown}
            unknownTest={!!unconfirmed}
            error={error}
            errorArea={errorArea}
            message={message}
            receipt={receipt}
            history={(calls.data?.items ?? []).filter(
              (item) => !selected || item.tool === selected,
            )}
            historyError={calls.error ? errorText(calls.error) : undefined}
            onReadOperation={(operation) => void readOperation(operation)}
            candidate={candidate}
            readOnly={!!historical || readOnly || detail.data?.capabilities.edit === false}
            onEdit={() => {
              setHistorical(null);
              setReadOnly(false);
            }}
          />
        ) : (
          <div className="mcp-loading-host">
            {detail.error ? (
              <StudioQueryError
                error={detail.error}
                retry={() => detail.refetch()}
                busy={detail.isFetching}
              >
                <Button variant="ghost" onClick={() => route.change({ resource: null, view: null })}>
                  返回 MCP
                </Button>
              </StudioQueryError>
            ) : (
              <div className="rw-state" role="status">
                <span>正在读取 MCP…</span>
              </div>
            )}
          </div>
        ))}

      <Dialog open={versionsOpen} onOpenChange={setVersionsOpen}>
        <DialogContent className="rw-modal mcp-dialog-sm">
          <DialogTitle>历史版本</DialogTitle>
          <DialogDescription>已发布版本只读，不影响已有 Agent 绑定。</DialogDescription>
          {isNew ? (
            <p className="mcp-empty-note">尚未保存配置</p>
          ) : versions.isPending ? (
            <p className="mcp-empty-note" role="status">
              正在读取版本…
            </p>
          ) : versions.error ? (
            <ErrorMessage message={errorText(versions.error)} />
          ) : versions.data?.items.length ? (
            <ul className="rw-versions">
              {versions.data.items.map((item) => (
                <li key={item.version}>
                  <strong>v{item.version}</strong>
                  <span className="mcp-version-time">
                    {new Date(item.publishedAt).toLocaleString('zh-CN')}
                  </span>
                  <span className="rw-spacer" />
                  <Button
                    size="sm"
                    disabled={busy || dirty || unknown || !!unconfirmed}
                    onClick={() => void openVersion(item.version)}
                  >
                    查看
                  </Button>
                </li>
              ))}
            </ul>
          ) : (
            <p className="mcp-empty-note">暂无发布版本</p>
          )}
          <div className="rw-modal-actions">
            <Button onClick={() => setVersionsOpen(false)}>关闭</Button>
          </div>
        </DialogContent>
      </Dialog>

      <Dialog
        open={publishOpen}
        onOpenChange={(open) => {
          if (!busy && !unknown) setPublishOpen(open);
        }}
      >
        <DialogContent className="rw-modal mcp-dialog-sm">
          <DialogTitle>发布新版本</DialogTitle>
          <DialogDescription>固定当前配置与工具目录，不影响已有运行绑定。</DialogDescription>
          {error && <ErrorMessage message={error} />}
          <div className="rw-modal-actions">
            <Button disabled={busy || unknown} onClick={() => setPublishOpen(false)}>
              取消
            </Button>
            <Button
              variant="default"
              disabled={busy}
              onClick={() => (unknown ? save() : publish())}
            >
              {unknown ? '核对原发布' : '确认发布'}
            </Button>
          </div>
        </DialogContent>
      </Dialog>

      {guard}
    </div>
  );
}
