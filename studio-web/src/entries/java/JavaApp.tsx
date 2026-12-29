import { displayError } from '@/shared/api/errorMessage';
import { useEffect, useRef, useState } from 'react';
import {
  Navigate,
  Route,
  Routes,
  useLocation,
  useNavigate,
  useParams,
  useSearchParams,
} from 'react-router';
import {
  Activity,
  ArrowLeft,
  Bot,
  Plus,
  RefreshCw,
  Save,
  Send,
  Settings2,
} from 'lucide-react';
import { AgentWorkspaceShell, Select } from '@/shared/ui';
import { SessionDownloads, SessionFileNotice, SessionFilePicker, useSessionFiles } from '@/shared/ui/SessionFiles';
import { RuntimeEngineSelector } from '@/features/agents/components/RuntimeEngineSelector';
import {
  api,
  key,
  type Configuration,
  type Definition,
  type Event,
  type Evidence,
  type Resources,
  type Session,
} from './api';
import {
  eventText,
  eventType,
  mergeEvents,
  runEvents,
  traceNodes,
} from './evidence';

const terminalEvents = new Set([
  'session.status_idle', 'session.error', 'session.interrupted', 'session.run_finished',
  'session.run_failed', 'session.run_cancelled', 'session.status_terminated',
]);

const blankDefinition = (): Definition => ({
  schemaVersion: 'agent-definition/1',
  name: '',
  entryMemberKey: 'main',
  members: [
    {
      key: 'main',
      name: '',
      model: null,
      systemPrompt: '',
      parameters: {},
      skills: [],
      mcpBindings: [],
      allowTargets: [],
    },
  ],
  limits: { maxIterations: 4, timeoutMs: 30_000 },
});

const workspaceSections = [
  { id: 'configure', label: '配置' },
  { id: 'chat', label: '对话' },
];

let unsavedChanges = false;

function useGuardedNavigate() {
  const navigate = useNavigate();
  return (path: string, replace = false) => {
    if (unsavedChanges && !window.confirm('有未保存的修改，确认离开？')) return;
    void navigate(path, { replace });
  };
}

function AgentListPage() {
  const navigate = useGuardedNavigate();
  const [items, setItems] = useState<
    { id: string; name: string; revision: string }[]
  >([]);
  const [error, setError] = useState('');
  const [loaded, setLoaded] = useState(false);

  useEffect(() => {
    let alive = true;
    void api<typeof items>('/agents')
      .then((list) => {
        if (alive) {
          setItems(list);
          setLoaded(true);
        }
      })
      .catch((cause) => {
        if (alive) setError(String(cause instanceof Error ? cause.message : cause));
      });
    return () => {
      alive = false;
    };
  }, []);

  return (
    <AgentWorkspaceShell
      title="Agent 操场"
      actions={[
        {
          label: '新建 Agent',
          kind: 'primary',
          icon: <Plus />,
          onClick: () => navigate('/agents/new'),
        },
      ]}
    >
      <div className="content">
        {error && (
          <p role="alert" className="error">
            {displayError(error)}
          </p>
        )}
        <div className="toolbar">
          <span>智能体</span>
          <span className="muted">{items.length} 项</span>
          <button
            onClick={() =>
              void api<typeof items>('/agents')
                .then(setItems)
                .catch((cause) => setError((cause as Error).message))
            }
          >
            <RefreshCw />
            刷新
          </button>
        </div>
        <div className="cards">
          {items.map((item) => (
            <button
              className="agent-card"
              key={item.id}
              onClick={() => navigate(`/agents/${item.id}/configure`)}
            >
              <Bot />
              <strong>{item.name}</strong>
              <span className="muted">已保存 · 等待发布</span>
              <span>打开应用 →</span>
            </button>
          ))}
        </div>
        {loaded && !items.length && (
          <p className="muted">暂无智能体，点击“新建 Agent”开始配置。</p>
        )}
      </div>
    </AgentWorkspaceShell>
  );
}

function AgentWorkspacePage() {
  const { id = 'new', tab = 'configure' } = useParams();
  const [searchParams] = useSearchParams();
  const navigate = useGuardedNavigate();

  const [saved, setSaved] = useState<Configuration | null>(null);
  const [definition, setDefinition] = useState<Definition>(blankDefinition);
  const [resources, setResources] = useState<Resources>({
    models: [],
    mcpBindings: [],
  });
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const [loaded, setLoaded] = useState(false);
  const [session, setSession] = useState<Session | null>(null);
  const [events, setEvents] = useState<Event[]>([]);
  const [text, setText] = useState('');
  const [running, setRunning] = useState(false);
  const [runId, setRunId] = useState('');
  const stream = useRef<AbortController | null>(null);
  const cursor = useRef('0');

  const dirty =
    loaded &&
    JSON.stringify(definition) !==
      JSON.stringify(saved?.definition ?? blankDefinition());

  useEffect(() => {
    let alive = true;
    stream.current?.abort();
    setLoaded(false);
    setSession(null);
    setEvents([]);
    setRunId('');
    setRunning(false);
    cursor.current = '0';
    void (async () => {
      try {
        const [config, catalog] = await Promise.all([
          id === 'new'
            ? Promise.resolve(null)
            : api<Configuration>(`/agents/${id}`),
          api<Resources>(`/resources${id === 'new' ? '' : `?agentId=${id}`}`),
        ]);
        if (alive) {
          setSaved(config);
          setDefinition(config?.definition ?? blankDefinition());
          setResources(catalog);
          setLoaded(true);
        }
      } catch (cause) {
        if (alive) {
          setError(String(cause instanceof Error ? cause.message : cause));
        }
      }
    })();
    return () => {
      alive = false;
      stream.current?.abort();
    };
  }, [id]);

  useEffect(() => {
    unsavedChanges = dirty;
    if (!dirty) return;
    const guard = (event: BeforeUnloadEvent) => event.preventDefault();
    window.addEventListener('beforeunload', guard);
    return () => {
      unsavedChanges = false;
      window.removeEventListener('beforeunload', guard);
    };
  }, [dirty]);

  const edit = (change: (draft: Definition) => void) => {
    setDefinition((current) => {
      const next = structuredClone(current);
      change(next);
      return next;
    });
  };

  async function save(openChat = false) {
    setError('');
    setBusy(true);
    try {
      const config = await api<Configuration>(
        saved
          ? `/agents/${saved.id}?expectedRevision=${saved.revision}`
          : '/agents',
        saved ? 'PUT' : 'POST',
        definition,
        key()
      );
      setSaved(config);
      setDefinition(config.definition);
      unsavedChanges = false;
      if (openChat) {
        const created = await api<Session>(
          '/sessions',
          'POST',
          { agentId: config.id, configurationRevision: config.revision },
          key()
        );
        navigate(`/agents/${config.id}/chat?session=${created.id}`);
      } else {
        navigate(`/agents/${config.id}/configure`);
      }
    } catch (cause) {
      setError((cause as Error).message);
    } finally {
      setBusy(false);
    }
  }

  async function loadEvidence(current: Session) {
    const evidence = await api<Evidence>(`/sessions/${current.id}/evidence`);
    const last = evidence.runtimeEvents
      .filter((item) => eventType(item) === 'session.run_started')
      .at(-1);
    setRunId(String(last?.payload?.run_id ?? ''));
    return evidence;
  }

  async function follow(current: Session) {
    stream.current?.abort();
    const controller = new AbortController();
    stream.current = controller;
    setRunning(true);
    try {
      const response = await fetch(
        `/v2/sessions/${current.id}/events/stream?after=${cursor.current}`,
        { signal: controller.signal }
      );
      if (!response.ok || !response.body) {
        throw new Error('事件连接失败，请刷新状态');
      }
      const reader = response.body.getReader();
      const decoder = new TextDecoder();
      let pending = '';
      while (true) {
        const { value, done } = await reader.read();
        if (done) break;
        pending += decoder.decode(value, { stream: true });
        let boundary;
        while ((boundary = pending.indexOf('\n\n')) >= 0) {
          const frame = pending.slice(0, boundary);
          pending = pending.slice(boundary + 2);
          const line = frame.split('\n').find((item) => item.startsWith('data:'));
          if (!line) continue;
          const event = JSON.parse(line.slice(5)) as Event;
          cursor.current = String(event.seq);
          setEvents((old) => mergeEvents(old, [event]));
          if (eventType(event) === 'session.run_started') {
            void loadEvidence(current).catch((cause) =>
              setError((cause as Error).message)
            );
          }
          if (terminalEvents.has(eventType(event))) {
            controller.abort();
            setRunning(false);
            await loadEvidence(current);
            return;
          }
        }
      }
      throw new Error('事件连接已断开；运行可能仍在继续，请刷新状态。');
    } catch (cause) {
      if (!controller.signal.aborted) {
        setError((cause as Error).message);
        setRunning(false);
      }
    }
  }

  const sessionIdParam = searchParams.get('session');
  const awaitingSession = !!sessionIdParam && session?.id !== sessionIdParam;
  const managed = !!sessionIdParam && !awaitingSession && session?.runner === 'managed';
  const files = useSessionFiles(tab === 'chat' && !awaitingSession && !managed ? JSON.stringify([id, sessionIdParam]) : null);
  useEffect(() => {
    if (tab !== 'chat') return;
    if (!sessionIdParam) {
      stream.current?.abort();
      setSession(null);
      setEvents([]);
      setRunId('');
      setRunning(false);
      cursor.current = '0';
      return;
    }
    let alive = true;
    void (async () => {
      try {
        const current = await api<Session>(`/sessions/${sessionIdParam}`);
        const page = await api<Event[]>(
          `/sessions/${sessionIdParam}/events?after=0`
        );
        if (!alive) return;
        setSession(current);
        setEvents(page);
        cursor.current = String(page.at(-1)?.seq ?? '0');
        if (page.length) {
          await loadEvidence(current);
          const last = eventType(page.at(-1)!);
          if (!terminalEvents.has(last)) {
            void follow(current);
          }
        }
      } catch (cause) {
        if (alive) setError((cause as Error).message);
      }
    })();
    return () => {
      alive = false;
      stream.current?.abort();
    };
  }, [tab, sessionIdParam]);

  async function send() {
    if (!text.trim() || running || busy || !saved || files.reading || awaitingSession) return;
    setBusy(true);
    setError('');
    let current = sessionIdParam ? session : null;
    try {
      if (!current) {
        current = await api<Session>(
          '/sessions',
          'POST',
          { agentId: saved.id, configurationRevision: saved.revision },
          key()
        );
        setSession(current);
        navigate(`/agents/${saved.id}/chat?session=${current.id}`, true);
      }
      // Session creation can be the first time we learn the actual runner.
      if (current.runner === 'managed' && files.files.length) {
        setError('本次消息和附件均未发送。请在工作台个人调试中检查附件授权，或仅发送文字。');
        return;
      }
      await api(`/sessions/${current.id}/messages`, 'POST',
        current.runner === 'managed' ? {text} : {text, ...files.payload}, key());
      files.clear();
      setText(value => value === text ? '' : value);
      void follow(current);
    } catch (cause) {
      setError((cause as Error).message);
      setRunning(false);
      if (current) void follow(current);
    } finally {
      setBusy(false);
    }
  }

  const member = definition.members[0];

  return (
    <AgentWorkspaceShell
      title={definition.name || '新建 Agent'}
      eyebrow="Agent 操场"
      leading={
        <button className="as-button" onClick={() => navigate('/agents')}>
          <ArrowLeft />
          返回
        </button>
      }
      sections={workspaceSections}
      activeSection={tab}
      onSectionChange={(section) => navigate(`/agents/${id}/${section}`)}
      actions={
        tab === 'configure'
          ? [
              {
                label: busy ? '正在保存…' : '保存',
                icon: <Save />,
                disabled: busy || !definition.name.trim(),
                onClick: () => void save(),
              },
              {
                label: '保存并试运行',
                kind: 'primary',
                disabled:
                  busy ||
                  !definition.name.trim() ||
                  !member.model ||
                  !member.systemPrompt.trim(),
                onClick: () => void save(true),
              },
            ]
          : []
      }
    >
      {error && (
        <div className="error" role="alert">
          {displayError(error)}
        </div>
      )}
      {tab === 'configure' ? (
        <div className="form-scroll">
          <form
            onSubmit={(event) => {
              event.preventDefault();
              void save();
            }}
          >
            <label>
              名称
              <input
                value={definition.name}
                maxLength={128}
                onChange={(event) =>
                  edit((draft) => {
                    draft.name = event.target.value;
                    draft.members[0].name = event.target.value;
                  })
                }
              />
            </label>
            <label>
              模型
              <Select
                aria-label="模型"
                value={member.model?.id ?? ''}
                onValueChange={(modelId) =>
                  edit((draft) => {
                    const found = resources.models.find(
                      (item) => item.id === modelId
                    );
                    draft.members[0].model = found
                      ? { id: modelId, revision: found.revision }
                      : null;
                  })
                }
              >
                <option value="">选择已配置模型</option>
                {resources.models.map((model) => (
                  <option key={model.id} value={model.id}>
                    {model.name} · 受控测试
                  </option>
                ))}
              </Select>
            </label>
            <RuntimeEngineSelector agentId={saved?.id} disabled={busy} />
            <label>
              指令
              <textarea
                rows={6}
                value={member.systemPrompt}
                onChange={(event) =>
                  edit((draft) => {
                    draft.members[0].systemPrompt = event.target.value;
                  })
                }
                placeholder="描述智能体的职责、任务及限制"
              />
            </label>
            <details>
              <summary>
                MCP 与 Skills{' '}
                <span>
                  {member.mcpBindings.length} 个连接 · {member.skills.length} 个
                  Skill
                </span>
              </summary>
              <div className="advanced">
                {resources.mcpBindings.map((binding) => (
                  <label className="check" key={binding.id}>
                    <input
                      type="checkbox"
                      checked={member.mcpBindings.some(
                        (pin) => pin.id === binding.id
                      )}
                      onChange={(event) =>
                        edit((draft) => {
                          draft.members[0].mcpBindings = event.target.checked
                            ? [
                                ...draft.members[0].mcpBindings,
                                { id: binding.id, revision: binding.revision },
                              ]
                            : draft.members[0].mcpBindings.filter(
                                (pin) => pin.id !== binding.id
                              );
                        })
                      }
                    />
                    {binding.name}
                    <span className="muted">
                      {binding.tools.join('、')} · 只读
                    </span>
                  </label>
                ))}
                {!resources.mcpBindings.length && (
                  <p className="muted">当前应用暂无已授权 MCP 连接。</p>
                )}
                <p className="muted">Skills：当前执行入口暂未开放。</p>
              </div>
            </details>
            <details>
              <summary>
                <Settings2 />
                高级配置 <span>模型参数、轮数与限制</span>
              </summary>
              <div className="advanced grid">
                {['temperature', 'top_p', 'max_tokens'].map((name) => (
                  <label key={name}>
                    {name}
                    <input
                      type="number"
                      step="any"
                      value={member.parameters[name] ?? ''}
                      placeholder="不发送"
                      onChange={(event) =>
                        edit((draft) => {
                          if (event.target.value === '') {
                            delete draft.members[0].parameters[name];
                          } else {
                            draft.members[0].parameters[name] = Number(
                              event.target.value
                            );
                          }
                        })
                      }
                    />
                  </label>
                ))}
                <label>
                  最大推理轮数
                  <input
                    type="number"
                    min={1}
                    max={32}
                    value={definition.limits.maxIterations}
                    onChange={(event) =>
                      edit((draft) => {
                        draft.limits.maxIterations = Number(event.target.value);
                      })
                    }
                  />
                </label>
                <p className="muted">
                  自定义总超时、用量预算和记忆策略暂未开放。
                </p>
              </div>
            </details>
            <details>
              <summary>
                协作成员 <span>{definition.members.length} 个成员</span>
              </summary>
              <div className="advanced muted">
                当前 Java 执行入口仅开放单智能体；已有成员配置会保留。
              </div>
            </details>
            <div className="form-status">
              {dirty ? '有未保存的修改' : '已保存配置'}
              {saved && (
                <span className="muted">
                  保存时间 {new Date(saved.createdAt).toLocaleString()}
                </span>
              )}
            </div>
          </form>
        </div>
      ) : (
        <div className="conversation">
          <div className="conversation-top">
            <span>{session ? `会话 ${session.id.slice(0, 8)}` : '新会话'}</span>
            <RuntimeEngineSelector
              compact
              session={session}
              agentId={saved?.id}
              disabled={running || busy}
              onEngineChanged={() => {
                files.clear();
                stream.current?.abort();
                setSession(null);
                setEvents([]);
                cursor.current = '0';
                setRunId('');
                navigate(`/agents/${id}/chat`);
              }}
            />
            <span className="status">
              {running ? '运行中' : events.length ? '运行记录' : '尚未开始'}
            </span>
            {session && (
              <button
                onClick={() =>
                  void loadEvidence(session)
                    .then((evidence) => {
                      setEvents(evidence.officialEvents);
                      cursor.current = String(
                        evidence.officialEvents.at(-1)?.seq ?? '0'
                      );
                    })
                    .catch((cause) => setError((cause as Error).message))
                }
              >
                <RefreshCw />
                刷新状态
              </button>
            )}
            {runId && session && (
              <button
                onClick={() =>
                  navigate(`/debug/${runId}?session=${session.id}`)
                }
              >
                <Activity />
                查看 Debug
              </button>
            )}
            <button
              disabled={running || busy}
              onClick={() => {
                files.clear();
                stream.current?.abort();
                setSession(null);
                setEvents([]);
                cursor.current = '0';
                setRunId('');
                navigate(`/agents/${id}/chat`);
              }}
            >
              新会话
            </button>
          </div>
          <div className="messages">
            {events
              .filter((event) =>
                ['user.message', 'agent.message', 'session.error'].includes(
                  eventType(event)
                )
              )
              .map((event) => (
                <div
                  className={`message ${eventType(event) === 'user.message' ? 'user' : 'assistant'}`}
                  key={event.seq}
                >
                  <span>
                    {eventType(event) === 'user.message'
                      ? '你'
                      : definition.name}
                  </span>
                  <p>
                    {eventText(event) || '本次运行发生错误，请查看 Debug。'}
                  </p>
                  {eventType(event) === 'user.message' && <SessionDownloads
                    sessionId={session?.id} runId={event.runId} files={event.payload?.attachments}/>}
                  {eventType(event) === 'agent.message' && <SessionDownloads generated
                    sessionId={session?.id} runId={event.runId} files={event.payload?.generatedFiles}/>}
                </div>
              ))}
          </div>
          <SessionFileNotice draft={files} disabled={running || busy}/>
          <div className="composer">
            <SessionFilePicker draft={files} disabled={running || busy}/>
            <textarea
              aria-label="发送消息"
              placeholder="输入消息"
              value={text}
              onChange={(event) => setText(event.target.value)}
              onKeyDown={(event) => {
                if (
                  event.key === 'Enter' &&
                  !event.shiftKey &&
                  !event.nativeEvent.isComposing
                ) {
                  event.preventDefault();
                  void send();
                }
              }}
            />
            <button
              aria-label="发送"
              disabled={busy || running || awaitingSession || files.reading || !text.trim()}
              onClick={() => void send()}
            >
              <Send />
            </button>
          </div>
        </div>
      )}
    </AgentWorkspaceShell>
  );
}

function JavaDebugPage() {
  const { runId = '' } = useParams();
  const [searchParams] = useSearchParams();
  const sessionId = searchParams.get('session');
  const navigate = useGuardedNavigate();
  const [evidence, setEvidence] = useState<Evidence | null>(null);
  const [error, setError] = useState('');
  const [selected, setSelected] = useState('');

  const refresh = () => {
    if (sessionId) {
      void api<Evidence>(`/sessions/${sessionId}/evidence`)
        .then(setEvidence)
        .catch((cause) => setError((cause as Error).message));
    } else {
      setError('缺少会话定位信息');
    }
  };

  useEffect(refresh, [sessionId]);

  const events = runEvents(evidence?.runtimeEvents ?? [], runId);
  const nodes = traceNodes(events);
  const node = nodes.find((item) => item.id === selected) ?? nodes[0];
  const root = nodes[0];

  return (
    <AgentWorkspaceShell
      title={evidence?.configuration.definition.name ?? 'Debug'}
      eyebrow="Debug"
      leading={
        <button
          className="as-button"
          disabled={!evidence}
          onClick={() =>
            evidence &&
            navigate(
              `/agents/${evidence.session.agentId}/chat?session=${evidence.session.id}`
            )
          }
        >
          <ArrowLeft />
          返回对话
        </button>
      }
      actions={[{ label: '刷新', icon: <RefreshCw />, onClick: refresh }]}
    >
      <div className="debug-scroll">
        {error && (
          <p className="error" role="alert">
            {displayError(error)}
          </p>
        )}
        <div className="run-summary">
          <span>
            Run <code>{runId}</code>
          </span>
          <span>
            事件区间{' '}
            {root?.start !== undefined && root.end !== undefined
              ? `${((root.end - root.start) / 1000).toFixed(2)} s`
              : '未采集'}
          </span>
          <span>Attempt：未采集</span>
        </div>
        {evidence && !events.length && (
          <p className="error">该会话未找到对应运行，未加载其他运行代替。</p>
        )}
        <div className="debug-grid">
          <section className="trace">
            <div className="toolbar">
              调用记录与时间轴 <span className="muted">父子关系未采集</span>
            </div>
            {nodes.map((item) => (
              <button
                key={item.id}
                className={`trace-row ${node?.id === item.id ? 'selected' : ''}`}
                onClick={() => setSelected(item.id)}
              >
                <span>
                  {item.kind === 'agent' ? <Bot /> : <Activity />}
                  <strong>{item.label}</strong>
                  <small>
                    {item.kind} · {item.id.slice(0, 12)}
                  </small>
                </span>
                <span className="timeline">
                  {item.start !== undefined &&
                  item.end !== undefined &&
                  root?.start !== undefined &&
                  root.end !== undefined ? (
                    <i
                      style={{
                        marginLeft: `${root.end > root.start ? Math.max(0, ((item.start - root.start) / (root.end - root.start)) * 100) : 0}%`,
                        width: `${root.end > root.start ? Math.max(1, ((item.end - item.start) / (root.end - root.start)) * 100) : 100}%`,
                      }}
                    />
                  ) : (
                    <small>调用关联或结束时间未采集</small>
                  )}
                </span>
              </button>
            ))}
          </section>
          <section className="node-details">
            <strong>{node?.label ?? '选择调用记录'}</strong>
            <dl>
              <dt>调用 ID</dt>
              <dd>{node?.kind === 'tool' ? node.id : '未采集'}</dd>
              <dt>父调用 ID</dt>
              <dd>未采集</dd>
              <dt>模型请求快照</dt>
              <dd>未采集</dd>
              <dt>记忆读写证据</dt>
              <dd>未采集</dd>
              <dt>模型内部推理</dt>
              <dd>未返回</dd>
            </dl>
            {node?.events.map((event) => (
              <details
                key={event.seq}
                open={node.kind === 'tool' || node.kind === 'output'}
              >
                <summary>{eventType(event)}</summary>
                <pre>{JSON.stringify(event.payload ?? event, null, 2)}</pre>
              </details>
            ))}
          </section>
        </div>
        <details className="raw-events">
          <summary>原始运行事件 · {events.length} 条</summary>
          <pre>{JSON.stringify(events, null, 2)}</pre>
        </details>
      </div>
    </AgentWorkspaceShell>
  );
}

export function JavaApp() {
  const location = useLocation();
  const navigate = useGuardedNavigate();
  const isDebug = location.pathname.startsWith('/debug/');

  return (
    <div className="app">
      <aside className="navigation">
        <div className="brand">
          <Bot />
          Agent Studio
        </div>
        <span className="nav-label">建设</span>
        <button
          className={!isDebug ? 'active' : ''}
          onClick={() => navigate('/agents')}
        >
          <Bot />
          Agent 操场
        </button>
        <span className="nav-label">观测</span>
        <span className={isDebug ? 'nav-current' : 'nav-disabled'}>
          <Activity />
          Debug
        </span>
        <footer>
          隔离测试空间<span>受控模型与只读测试工具</span>
        </footer>
      </aside>
      <main className="main">
        <Routes>
          <Route path="/agents" element={<AgentListPage />} />
          <Route path="/agents/:id" element={<AgentWorkspacePage />} />
          <Route path="/agents/:id/:tab" element={<AgentWorkspacePage />} />
          <Route path="/debug/:runId" element={<JavaDebugPage />} />
          <Route path="*" element={<Navigate to="/agents" replace />} />
        </Routes>
      </main>
    </div>
  );
}
