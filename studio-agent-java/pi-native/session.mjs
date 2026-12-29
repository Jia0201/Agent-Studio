import { strict as assert } from 'node:assert';
import { randomUUID } from 'node:crypto';
import { lstatSync, readFileSync, realpathSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';

const version = '1.12.0';
// This ID is persisted in v1 checkpoints. Keep it stable across compatible SDK upgrades.
const engine = 'pi-coding-agent-1.10.0';

function installedEntry(name) {
  const root = new URL('./node_modules/' + name + '/', import.meta.url);
  const manifest = new URL('package.json', root);
  assert.equal(realpathSync(manifest), fileURLToPath(manifest));
  const pkg = JSON.parse(readFileSync(manifest, 'utf8'));
  assert.equal(pkg.name, name);
  assert.equal(pkg.version, version);
  const entry = new URL('dist/index.js', root);
  assert.equal(import.meta.resolve(name), entry.href);
  return entry;
}

// Pi 1.12.0 ships a bundled build of the same SDK. Select the module before accepting
// input. Only an absent bundle permits the regular entry, never a failed import or turn.
function codingEntry() {
  const entry = installedEntry('@earendil-works/pi-coding-agent');
  const bundle = new URL('bundle/index.js', entry);
  const file = lstatSync(bundle, { throwIfNoEntry: false });
  if (!file) return entry;
  assert(file.isFile());
  assert.equal(realpathSync(bundle), fileURLToPath(bundle));
  return bundle;
}

const [{
  createAgentSession, createExtensionRuntime, ModelRuntime, SessionManager, SettingsManager, VERSION,
}, {
  AssistantMessageEventStream, getCurrentSystemPrompt, InMemoryCredentialStore, InMemoryModelsStore,
}] = await Promise.all([import(codingEntry()), import(installedEntry('@earendil-works/pi-ai'))]);
assert.equal(VERSION, version);
assert([createAgentSession, createExtensionRuntime, ModelRuntime?.create, SessionManager?.create, SessionManager?.open,
  SettingsManager?.inMemory, AssistantMessageEventStream, getCurrentSystemPrompt, InMemoryCredentialStore,
  InMemoryModelsStore].every(api => typeof api === 'function'));

const reserved = new Set(['bash', 'read', 'write', 'edit', 'grep', 'find', 'ls', 'powershell']);
const entryTypes = new Set(['message', 'model_change', 'thinking_level_change', 'compaction']);
const object = value => value !== null && typeof value === 'object' && !Array.isArray(value);
const keys = (value, allowed) => object(value) && Object.keys(value).every(key => allowed.includes(key));
const nonempty = text => typeof text === 'string' && text.trim().length > 0;
const virtualCwd = '/studio';

function validate(request) {
  assert(keys(request, ['id', 'runtime', 'op', 'text', 'init', 'checkpoint']));
  assert(request.op === 'turn' && request.runtime === 'pi');
  assert(typeof request.id === 'string' && /^[a-f0-9]{32}$/.test(request.id));
  const { init, text } = request;
  assert(nonempty(text) && keys(init, ['systemPrompt', 'tools', 'maxIters', 'piCompaction', 'contextWindow', 'nativeCompaction', 'nativeTools']));
  assert(typeof init.systemPrompt === 'string' && Array.isArray(init.tools));
  assert(Number.isInteger(init.maxIters) && init.maxIters > 0 && init.maxIters <= 32);
  assert(init.nativeCompaction === undefined || typeof init.nativeCompaction === 'boolean');
  if (init.piCompaction !== undefined) {
    assert(init.nativeCompaction !== false && keys(init.piCompaction, ['reserveTokens', 'keepRecentTokens']));
    for (const n of Object.values(init.piCompaction)) assert(Number.isInteger(n) && n >= 0 && n <= 2147483646);
  }
  const names = new Set();
  if (init.nativeTools !== undefined) {
    assert(Array.isArray(init.nativeTools) && init.nativeTools.length <= 2);
    assert(init.nativeTools.every(tool => ['subagent', 'update_plan'].includes(tool.name)));
  }
  for (const tool of [...init.tools, ...(init.nativeTools ?? [])]) {
    assert(keys(tool, ['name', 'description', 'parametersSchema']) && typeof tool.name === 'string');
    assert(/^[a-zA-Z0-9_][a-zA-Z0-9_-]{0,63}$/.test(tool.name) && !reserved.has(tool.name));
    assert(!names.has(tool.name) && typeof tool.description === 'string' && object(tool.parametersSchema));
    names.add(tool.name);
  }
  return names;
}

function load(checkpoint) {
  // This directory is private to one invocation. It is never accepted over RPC.
  const dir = process.cwd();
  if (checkpoint === undefined) return SessionManager.create(virtualCwd, dir);
  if (keys(checkpoint, ['engine', 'textTurns']) && checkpoint.engine === engine && Array.isArray(checkpoint.textTurns)) {
    // A cross-engine rebind imports pairs of committed public texts. Let Pi assign
    // all tree and branch identifiers. Never restore instructions, calls or tools.
    const texts = checkpoint.textTurns;
    assert(texts.length > 0 && texts.length <= 4096 && texts.length % 2 === 0 && texts.every(nonempty));
    assert(Buffer.byteLength(JSON.stringify(checkpoint)) <= 4 << 20);
    const tree = SessionManager.create(virtualCwd, dir);
    for (let i = 0; i < texts.length; i += 2) {
      tree.appendMessage({ role: 'user', content: [{ type: 'text', text: texts[i] }], timestamp: Date.now() });
      tree.appendMessage({ ...assistant('studio-stdio', 'pinned', 'studio'), content: [{ type: 'text', text: texts[i + 1] }] });
    }
    return tree;
  }
  assert(keys(checkpoint, ['engine', 'sessionId', 'entries', 'leafId', 'jsonl']) && checkpoint.engine === engine);
  assert(Buffer.byteLength(JSON.stringify(checkpoint)) <= 4 << 20);
  const { sessionId, leafId } = checkpoint;
  let { jsonl, entries } = checkpoint;
  if (jsonl !== undefined) {
    assert(entries === undefined && nonempty(jsonl) && jsonl.endsWith('\n'));
    const lines = jsonl.slice(0, -1).split('\n');
    assert(lines.length <= 4097);
    const header = JSON.parse(lines.shift());
    assert(keys(header, ['type', 'version', 'id', 'timestamp', 'cwd']) && header.type === 'session'
      && header.version === 3 && header.id === sessionId && header.cwd === virtualCwd && nonempty(header.timestamp));
    entries = lines.map(line => JSON.parse(line));
  }
  assert(/^[0-9a-f-]{36}$/.test(sessionId) && Array.isArray(entries) && entries.length <= 4096);
  const ids = new Set();
  for (const entry of entries) {
    assert(entryTypes.has(entry.type) && typeof entry.id === 'string' && /^[0-9a-f]{8}$/.test(entry.id) && !ids.has(entry.id));
    assert(entry.parentId === null || ids.has(entry.parentId));
    if (entry.type === 'message') {
      assert(['system', 'user', 'assistant', 'toolResult'].includes(entry.message.role));
    }
    if (entry.type === 'compaction') assert(ids.has(entry.firstKeptEntryId) && nonempty(entry.summary));
    ids.add(entry.id);
  }
  assert(ids.has(leafId));
  if (jsonl === undefined) {
    // One-time import of the former entry array. The SDK supplies the file header.
    const header = SessionManager.create(virtualCwd, dir, { id: sessionId }).getHeader();
    jsonl = [header, ...entries].map(entry => JSON.stringify(entry)).join('\n') + '\n';
  }
  const path = join(dir, 'resume.jsonl');
  writeFileSync(path, jsonl, { flag: 'wx', mode: 0o600 });
  const tree = SessionManager.open(path, dir, virtualCwd);
  assert(tree.getSessionId() === sessionId && tree.getEntries().length === entries.length);
  // Pi uses the last entry by default. Honor the selected branch instead.
  tree.branch(leafId);
  return tree;
}

// Do not run the CLI's project-context, extension, template, or filesystem discovery.
function resources(prompt) {
  const runtime = createExtensionRuntime();
  return {
    getExtensions: () => ({ extensions: [], errors: [], runtime }),
    getSkills: () => ({ skills: [], diagnostics: [] }),
    getPrompts: () => ({ prompts: [], diagnostics: [] }),
    getThemes: () => ({ themes: [], diagnostics: [] }),
    getAgentsFiles: () => ({ agentsFiles: [] }),
    getSystemPrompt: () => prompt || ' ',
    getAppendSystemPrompt: () => [],
    extendResources() {},
    async reload() {},
  };
}

function messagesForGateway(messages, system) {
  const result = [];
  if (system) result.push({ role: 'system', content: system, toolCalls: [], toolCallId: null, name: null });
  for (const message of messages) {
    if (message.role === 'system') continue;
    const tool = message.role === 'toolResult';
    assert(tool || message.role === 'user' || message.role === 'assistant');
    const call = {
      role: tool ? 'tool' : message.role, content: '', toolCalls: [],
      toolCallId: tool ? message.toolCallId : null, name: tool ? message.toolName : null,
    };
    if (typeof message.content === 'string') call.content = message.content;
    else for (const part of message.content) {
      if (part.type === 'text') call.content += part.text;
      else if (part.type === 'toolCall' && message.role === 'assistant') {
        call.toolCalls.push({ id: part.id, name: part.name, argumentsJson: JSON.stringify(part.arguments) });
      } else throw new Error('Unsupported content');
    }
    result.push(call);
  }
  assert(result.length <= 4096);
  return result;
}

function assistant(api, model, provider) {
  return {
    role: 'assistant', api, model, provider, timestamp: Date.now(), stopReason: 'stop', content: [],
    // Gateway RPC carries no provider usage. All zeros invoke Pi's native token estimator.
    usage: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0, totalTokens: 0,
      cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0, total: 0 } },
  };
}

// Pi invokes this provider for both agent requests and its own compaction prompts.
function gateway(init, names, exchange, tree) {
  // Pi keeps extension tool results on the selected branch. Recover only this branch's
  // most recent plan when a session resumes, including after context compaction.
  const native = new Set((init.nativeTools ?? []).map(tool => tool.name));
  const previous = native.has('update_plan') && tree.getBranch().findLast(entry =>
    entry.type === 'message' && entry.message.role === 'toolResult' &&
    entry.message.toolName === 'update_plan' && entry.message.details?.studioPlan);
  let plan = previous?.message?.details?.studioPlan;
  let failed = false, complete = false, calls = 0, summaries = 0, compacting = false;
  const issued = new Set(), pending = new Map();

  async function generate(context) {
    assert(!failed && pending.size === 0);
    failed = true;
    const summary = compacting;
    if (summary) assert(init.nativeCompaction !== false && ++summaries <= init.maxIters);
    else assert(!complete && ++calls <= init.maxIters);
    const system = summary ? getCurrentSystemPrompt(context.messages) : init.systemPrompt;
    const messages = messagesForGateway(context.messages, system);
    const value = await exchange({ op: summary ? 'summarize' : 'model', messages });
    assert(keys(value, ['text', 'reasoning', 'toolCalls', 'finishReason']));
    assert(typeof value.text === 'string' && typeof value.reasoning === 'string' && typeof value.finishReason === 'string');
    assert(Array.isArray(value.toolCalls) && value.toolCalls.length <= 32);
    assert(!summary || value.finishReason === 'stop');
    const content = value.text ? [{ type: 'text', text: value.text }] : [];
    for (const { id, name, argumentsJson } of value.toolCalls) {
      assert(!summary && calls < init.maxIters && names.has(name) && nonempty(id) && !issued.has(id));
      const args = JSON.parse(argumentsJson);
      assert(object(args));
      issued.add(id);
      pending.set(id, { name, args: structuredClone(args) });
      content.push({ type: 'toolCall', id, name, arguments: args });
    }
    if (!pending.size) {
      assert(nonempty(value.text));
      if (!summary) complete = true;
    }
    failed = false;
    return content;
  }

  function streamSimple(model, context) {
    const stream = new AssistantMessageEventStream();
    const partial = assistant(model.api, model.id, model.provider);
    stream.push({ type: 'start', partial });
    generate(context).then(content => {
      const reason = pending.size ? 'toolUse' : 'stop';
      stream.push({ type: 'done', reason, message: { ...partial, content, stopReason: reason } });
    }).catch(() => {
      failed = true;
      stream.push({ type: 'error', reason: 'error', error: { ...partial, stopReason: 'error', errorMessage: 'STUDIO_CALL_FAILED' } });
    });
    return stream;
  }

  // The gateway restores the selected member's own AgentSession under fresh
  // grants. This worker never receives another member's transcript or credentials.
  const customTools = [...init.tools, ...(init.nativeTools ?? [])].map(tool => ({
    name: tool.name, label: tool.name, description: tool.description, parameters: tool.parametersSchema,
    executionMode: 'sequential',
    async execute(id, args) {
      assert(!failed && !complete);
      failed = true;
      assert.deepEqual(pending.get(id), { name: tool.name, args });
      pending.delete(id);
      let text, details;
      if (native.has(tool.name) && tool.name === 'subagent') {
        text = await exchange({ op: 'member', key: args.agent_id });
        assert(nonempty(text));
      } else if (native.has(tool.name) && tool.name === 'update_plan') {
        assert(Array.isArray(args.todos) && args.todos.length > 0);
        plan = { revision: (plan?.revision ?? 0) + 1, todos: structuredClone(args.todos) };
        details = { studioPlan: plan };
        text = JSON.stringify(plan);
      } else {
        text = await exchange({ op: 'tool', name: tool.name, arguments: args });
      }
      assert(typeof text === 'string');
      failed = false;
      return { content: [{ type: 'text', text }], details };
    },
  }));

  return {
    streamSimple, customTools,
    observe(event) {
      if (event.type === 'compaction_start') compacting = true;
      if (event.type === 'compaction_end') {
        compacting = false;
        if (event.errorMessage || event.aborted || event.willRetry) failed = true;
      }
    },
    check() { assert(complete && !failed && !compacting && !pending.size); },
  };
}

export async function run(request, exchange) {
  const names = validate(request);
  const { init } = request;
  const tree = load(request.checkpoint);
  const port = gateway(init, names, exchange, tree);
  const modelRuntime = await ModelRuntime.create({
    credentials: new InMemoryCredentialStore(), modelsStore: new InMemoryModelsStore(),
    modelsPath: null, allowModelNetwork: false, refreshOnCreate: false,
  });
  const contextWindow = init.contextWindow ?? 65536;
  assert(Number.isSafeInteger(contextWindow) && contextWindow > 0 && contextWindow <= 2147483647);
  modelRuntime.registerProvider('studio', {
    baseUrl: 'https://studio.invalid', apiKey: randomUUID(), api: 'studio-stdio', streamSimple: port.streamSimple,
    models: [{ id: 'pinned', name: 'Pinned', reasoning: false, input: ['text'],
      cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0 }, contextWindow, maxTokens: Math.min(8192, contextWindow) }],
  });
  const model = modelRuntime.getModel('studio', 'pinned');
  assert(model);
  // Preserve native Pi defaults unless the pinned deployment cannot fit both budgets.
  const compaction = init.piCompaction ?? (contextWindow <= 16384 + 20000
    ? { reserveTokens: Math.floor(contextWindow / 4), keepRecentTokens: Math.floor(contextWindow * 20000 / 65536) }
    : {});
  const settingsManager = SettingsManager.inMemory({
    retry: { enabled: false, maxRetries: 0, provider: { maxRetries: 0 } }, cacheWarming: 'off',
    compaction: { enabled: init.nativeCompaction ?? true, ...compaction },
  });
  const policy = settingsManager.getCompactionSettings(model);
  assert(!policy.enabled || policy.reserveTokens + policy.keepRecentTokens < contextWindow);
  const { session } = await createAgentSession({
    cwd: virtualCwd, agentDir: process.cwd(), modelRuntime, model, settingsManager, sessionManager: tree,
    resourceLoader: resources(init.systemPrompt), thinkingLevel: 'off',
    noTools: 'all', tools: [...names], customTools: port.customTools,
  });
  try {
    assert.deepEqual(new Set(session.getActiveToolNames()), names);
    session.subscribe(port.observe);
    await session.prompt(request.text, { expandPromptTemplates: false });
    await session.waitForIdle();
    port.check();
    // getLastAssistantText trims whitespace. The gateway checks the exact final response.
    const last = tree.getBranch().findLast(entry => entry.type === 'message' && entry.message.role === 'assistant');
    assert(last?.message.stopReason === 'stop');
    const output = last.message.content.map(part => part.text).join('');
    assert(nonempty(output));
    assert(tree.isPersisted() && tree.getEntries().length <= 4096);
    const file = tree.getSessionFile();
    assert(lstatSync(file).size <= 4 << 20);
    const checkpoint = { engine, sessionId: tree.getSessionId(), jsonl: readFileSync(file, 'utf8'), leafId: tree.getLeafId() };
    assert(Buffer.byteLength(JSON.stringify(checkpoint)) <= 4 << 20);
    return { output, checkpoint };
  } finally {
    session.dispose();
  }
}
