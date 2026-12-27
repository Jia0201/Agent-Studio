package io.agentstudio.agent.runtime.gateway;

import static io.agentstudio.agent.runtime.gateway.SessionNode.JSON;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.agent.runtime.gateway.storage.RuntimeJournal;
import io.agentstudio.agent.runtime.spi.RuntimeKind;
import io.agentstudio.agent.runtime.spi.RuntimeAgentSpec;
import io.agentstudio.agent.runtime.spi.RuntimeChatSession;
import io.agentstudio.agent.runtime.spi.RuntimeEvent;
import io.agentstudio.agent.runtime.spi.RuntimeEventSink;
import io.agentstudio.agent.runtime.support.SessionCall;
import io.agentstudio.agent.runtime.support.NativeTeam;
import io.agentstudio.sandbox.worker.SessionConversation;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/** State owned by a single isolated session and its active turn. */
final class IsolatedRuntimeState {
    private static final org.slf4j.Logger LOG =
            org.slf4j.LoggerFactory.getLogger(IsolatedRuntimeState.class);
    private IsolatedRuntimeState() {}

    static final class Run {
        final String id;
        final TurnFiles files;
        final TurnPython python;
        final CompletableFuture<RuntimeEvent> admitted = new CompletableFuture<>();
        final String builderContext;
        final long receivedAt;
        TeamConversation team;
        long admittedAt;
        boolean reused;
        RuntimeJournal.CompactionSwitch compaction = new RuntimeJournal.CompactionSwitch(true, false);

        final TurnEvents events;
        final RuntimeJournal journal;
        Run(TurnFiles files, TurnPython python, String session, RuntimeEventSink sink, TurnEvents.Policy policy,
                long receivedAt, String builderContext, LoopGuard.Policy loopPolicy) {
            this.guard = new LoopGuard(loopPolicy);
            this.builderContext = builderContext;
            this.receivedAt = receivedAt;
            this.files = files;
            this.python = python;
            this.id = python == null ? files.runId() : python.runId();
            journal = sink instanceof GatewayPersistence store ? store.journal : null;
            events = new TurnEvents(session, id, sink, policy);
        }
        final SessionCall transport = new SessionCall();
        final Set<SessionCall> memberCalls = java.util.concurrent.ConcurrentHashMap.newKeySet();
        volatile long deadline;
        final AtomicBoolean cancelled = transport.cancelled();
        final AtomicBoolean firstPreview = new AtomicBoolean();
        volatile boolean finished;
        ScheduledFuture<?> heartbeat;
        volatile Thread worker;
        volatile boolean timedOut;
        volatile String failureCode;
        final LoopGuard guard;
        TaskAcceptance acceptance;
        volatile boolean contextLimit;

        // An aborted model or tool can report another error after a failed renewal.
        synchronized void fail(String code) {
            if (!finished && (failureCode == null || "RUNTIME_RUN_INTERRUPTED".equals(code))) failureCode = code;
        }

        void startBudget(long start, long budgetMs) {
            deadline = start + TimeUnit.MILLISECONDS.toNanos(budgetMs);
            transport.deadline(deadline);
        }

        boolean renewable() {
            return !finished && !cancelled.get() && !timedOut && System.nanoTime() < deadline;
        }

        // Submission and eviction can also observe expiry before a busy timer wakes.
        void cancelIfExpired() {
            if (!finished && !cancelled.get() && deadline != 0 && System.nanoTime() >= deadline) {
                timedOut = true;
                cancel();
            }
        }

        // Called under the session monitor immediately before publishing any reply.
        synchronized String finish(boolean success, ObjectNode terminal) {
            if (finished) throw new IllegalStateException("RUNTIME_RUN_INACTIVE");
            finished = true;
            worker = null;
            if ("RUNTIME_RUN_INTERRUPTED".equals(failureCode)) terminal.put("code", failureCode);
            else if (timedOut || (!cancelled.get() && System.nanoTime() >= deadline)) {
                timedOut = true;
                terminal.put("code", "TEAM_EXECUTION_TIMEOUT");
            } else if (cancelled.get()) return "cancelled";
            else if (failureCode != null) terminal.put("code", failureCode);
            else if (success) return "succeeded";
            else terminal.put("code", contextLimit ? "RUNTIME_CONTEXT_LIMIT" : "SANDBOX_EXECUTION_FAILED");
            return "failed";
        }

        void cancel() {
            if (heartbeat != null) heartbeat.cancel(false);
            transport.cancel();
            memberCalls.forEach(SessionCall::cancel);
            if (python != null) python.cancel();
            Thread thread = worker;
            if (thread != null) thread.interrupt();
        }
    }

    static final class Session {
        final String slot;
        final String owner;
        final RuntimeAgentSpec spec;
        final TeamBinding team;
        final NativeTeam nativeTeam;
        final RuntimeChatSession chat;
        volatile boolean closed;
        boolean initialized;
        boolean compactionEnabled;
        private Integer contextWindow;
        long idleSince = System.nanoTime();
        SessionConversation conversation;
        SessionPermissions.Catalog catalog;
        long catalogAt;
        long catalogSequence;
        boolean reserved;
        byte[] committedDigest;
        CompletableFuture<Session> preparing;
        final Set<String> admittedIds = new HashSet<>();
        Run active;

        Session(String owner, RuntimeAgentSpec spec, RuntimeChatSession chat, TeamBinding team) throws Exception {
            this.owner = owner;
            this.spec = spec;
            this.team = team;
            nativeTeam = team == null ? NativeTeam.NONE : NativeTeam.of(chat.runtimeKind(),
                    team.members(), "plan".equals(team.mode()), team.steps());
            this.chat = chat;
            String key = String.join("/", owner, chat.tenant(), chat.namespace(), spec.id(),
                    chat.sessionId(), chat.runtimeKind().id());
            slot = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(key.getBytes(StandardCharsets.UTF_8)));
        }

        ObjectNode initialization(SessionPermissions permissions, boolean piSdk, boolean durable,
                boolean compaction) throws Exception {
            return initialization(permissions, piSdk, durable, compaction, spec.definitionFiles());
        }

        ObjectNode initialization(SessionPermissions permissions, boolean piSdk, boolean durable,
                boolean compaction, Map<String, String> compactionFiles) throws Exception {
            return initialization(permissions, piSdk, durable, compaction, compactionFiles, null);
        }

        ObjectNode initialization(SessionPermissions permissions, boolean piSdk, boolean durable,
                boolean compaction, Map<String, String> compactionFiles, SessionCall transport) throws Exception {
            var kind = chat.runtimeKind();
            if (catalog == null) {
                catalog = permissions.catalog(spec, true, transport);
                if (team != null && !team.members().isEmpty())
                    catalog = catalog.withTeamTools(TeamConversation.stateTools());
                catalogAt = System.nanoTime();
            }
            var init = JSON.createObjectNode().put("systemPrompt", spec.systemPrompt())
                    .put("maxIters", spec.maxIters());
            init.set("tools", JSON.valueToTree(catalog.tools()));
            if (durable && (kind == RuntimeKind.AGENTSCOPE || piSdk)) {
                // The team may inherit settings, but each session uses its own pinned model.
                if (contextWindow == null) contextWindow = permissions.resolver()
                        .contextWindow(spec.modelId(), SessionPermissions.modelPins(spec), transport);
                if (contextWindow > 0) init.put("contextWindow", contextWindow);
            }
            if (nativeTeam.plan()) {
                init.put("systemPrompt", spec.systemPrompt()
                        + "\nPlan the work before acting."
                        + (kind == RuntimeKind.GOOGLE_ADK ? " Keep the plan internal and adapt it to tool results."
                                : " Track progress with the available native planning tools.")
                        + " Use no more than " + team.steps() + " steps. Return only the final response.");
            }
            if (piSdk && !nativeTeam.tools().isEmpty())
                init.set("nativeTools", JSON.valueToTree(nativeTeam.tools()));
            if (durable && kind != RuntimeKind.PI) {
                init.put("nativeCompaction", true);
                if (!compaction) init.put("compactionPaused", true);
            } else if (piSdk && !compaction) {
                init.put("nativeCompaction", false);
            }
            String selected = switch (kind) {
                case AGENTSCOPE -> "harnessCompaction";
                case GOOGLE_ADK -> "adkCompaction";
                case PI -> "piCompaction";
            };
            for (String key : List.of("harnessCompaction", "adkCompaction", "piCompaction")) {
                var setting = compactionFiles.get("studio/" + key + ".json");
                if (setting == null) continue;
                if (!selected.equals(key) || !durable || (kind == RuntimeKind.PI && !piSdk))
                    throw new IsolatedRuntimeEngine.Unavailable("NATIVE_COMPACTION_UNSUPPORTED");
                // Pi forbids overrides when disabled. Leave the immutable definition intact.
                if (kind != RuntimeKind.PI || compaction) init.set(key, JSON.readTree(setting));
            }
            return init;
        }

        SessionConversation newConversation() {
            return new SessionConversation(Path.of(System.getProperty("java.io.tmpdir")), nativeTeam);
        }

        void prepareAgentScope(SessionPermissions permissions, Executor executor) {
            // Keep preparation isolated. An abandoned initializer must never mutate a later turn.
            preparing = CompletableFuture.supplyAsync(() -> {
                Session prepared = null;
                try {
                    prepared = new Session(owner, spec, chat, team);
                    var init = prepared.initialization(permissions, false, true, true);
                    prepared.conversation = prepared.newConversation();
                    prepared.conversation.prepare(chat.runtimeKind().id(), init);
                    return prepared;
                } catch (Exception | LinkageError failure) {
                    LOG.warn("RUNTIME_PREPARATION_FAILED");
                    discard(prepared);
                    return null;
                }
            }, executor);
        }

        boolean awaitPreparation(Run run, int timeoutMs) throws Exception {
            if (preparing == null) return false;
            try {
                if (run.cancelled.get()) throw new InterruptedException();
                long budget = Math.min(run.deadline - System.nanoTime(), TimeUnit.MILLISECONDS.toNanos(timeoutMs));
                if (budget <= 0) throw new TimeoutException();
                var prepared = preparing.get(budget, TimeUnit.NANOSECONDS);
                if (run.cancelled.get()) throw new InterruptedException();
                if (System.nanoTime() >= run.deadline) throw new TimeoutException();
                preparing = null;
                if (prepared == null) return false;
                conversation = prepared.conversation;
                catalog = prepared.catalog;
                catalogAt = prepared.catalogAt;
                contextWindow = prepared.contextWindow;
                compactionEnabled = true;
                return true;
            } catch (TimeoutException timeout) {
                if (System.nanoTime() >= run.deadline) {
                    run.timedOut = true;
                    throw timeout;
                }
                LOG.warn("RUNTIME_PREPARATION_TIMEOUT");
                return false;
            } finally {
                discardPreparation();
            }
        }

        void discardPreparation() {
            if (preparing != null) {
                preparing.thenAccept(Session::discard);
                preparing = null;
            }
        }

        private static void discard(Session prepared) {
            if (prepared == null || prepared.conversation == null) return;
            try { prepared.conversation.close(); }
            catch (Exception cleanup) { LOG.warn("RUNTIME_PREPARATION_CLEANUP_FAILED"); }
        }

        synchronized void releaseSlot(Semaphore warmSlots) {
            if (reserved) {
                reserved = false;
                warmSlots.release();
            }
        }

        void release(SessionNode node, Semaphore warmSlots) throws Exception {
            initialized = false;
            discardPreparation();
            committedDigest = null;
            releaseSlot(warmSlots);
            if (!node.executionOnly()) node.destroy(slot);
            else if (conversation != null) {
                var previous = conversation;
                conversation = null;
                previous.close();
            }
        }
    }
}
