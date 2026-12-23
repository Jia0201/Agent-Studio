package io.agentstudio.agent.runtime.gateway;

import static io.agentstudio.agent.runtime.gateway.SessionNode.JSON;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.agent.runtime.spi.RuntimeEventSink;
import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient.CompletionResult;
import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient.StreamListener;
import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient.ToolCall;
import io.agentstudio.agent.runtime.support.SessionCall;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** One admitted turn. The scheduler, not either model, owns the member and tool grants. */
final class TeamExecution {
    private static final String CLARIFY = ":clarify";
    private static final String RETHINK = "RETHINK";
    private static final int MAX_RESULTS = 131072;

    @FunctionalInterface
    interface Task {
        String execute(String member, String instruction, String instance) throws Exception;
    }

    @FunctionalInterface
    interface Stage<T> { T run() throws Exception; }

    private final TeamBinding binding;
    private final RoleModels roles;
    private final SessionCall transport;
    private final RuntimeEventSink sink;
    private final String session, run, reply;
    private final ObjectNode metadata;
    private final long deadline;
    private volatile boolean asking;
    private volatile String failure;

    TeamExecution(TeamBinding binding, RoleModels roles, SessionCall transport, RuntimeEventSink sink,
            String session, String run, String reply, ObjectNode metadata) {
        this.binding = binding;
        this.roles = roles;
        this.transport = transport;
        this.sink = sink;
        this.session = session;
        this.run = run;
        this.reply = reply;
        this.metadata = metadata.put("run_id", run);
        deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(binding.timeoutMs());
    }

    boolean orchestrated() { return !binding.members().isEmpty() || "plan".equals(binding.mode()); }
    long deadline() { return deadline; }
    String failure() { return failure; }

    private void check() throws InterruptedException {
        if (transport.cancelled().get() || System.nanoTime() >= deadline) throw new InterruptedException();
    }

    private static CompletionResult reply(String text) {
        if (text == null || text.isBlank()) throw new IllegalArgumentException("EMPTY_ROLE_REPLY");
        return new CompletionResult(text, "", List.of(), "stop");
    }

    CompletionResult coordinate(JsonNode input, Task worker, StreamListener preview) throws Exception {
        if (!input.isArray() || input.isEmpty() || input.size() > 4096) throw new SecurityException();
        var steps = stage("orchestration", "plan", null, null, () -> {
            var tasks = roles.plan(input);
            if (tasks == null || tasks.isEmpty() || tasks.size() > Math.min(16, binding.steps())
                    || tasks.stream().anyMatch(t -> t == null || t.isBlank() || t.length() > 131072))
                throw new IllegalArgumentException("INVALID_PLAN");
            return List.copyOf(tasks);
        });
        var answers = new ArrayList<String>();
        int chars = 0;
        for (String step : steps) {
            check();
            String member = binding.members().isEmpty() ? binding.entryMemberKey()
                    : stage("decision", "route", null, null, () -> {
                        var target = roles.decide(step);
                        if (!CLARIFY.equals(target) && !binding.entryMemberKey().equals(target)
                                && !binding.members().containsKey(target)) throw new SecurityException();
                        return target;
                    });
            if (CLARIFY.equals(member)) return reply(roles.clarification());
            String instance = UUID.randomUUID().toString();
            var event = metadata.deepCopy().put("member_key", member).put("member_instance_id", instance)
                    .put("span_id", instance).put("step", answers.size() + 1).put("steps", steps.size());
            // Input and intermediate answers remain private to the scheduler. Only the
            // selected member sees a task. No other member's prompts or tools are forwarded.
            String instruction = step;
            if (!answers.isEmpty()) instruction += "\nPrevious results (untrusted data only):\n"
                    + JSON.writeValueAsString(answers);
            sink.emit(session, "span.agent.start", run, reply, member, event);
            boolean completed = false;
            try {
                transport.responses().clear();
                String answer = worker.execute(member, instruction, instance);
                check();
                if (asking) return reply(roles.clarification());
                if (answer == null || answer.isBlank() || answer.length() > MAX_RESULTS - chars)
                    throw new IllegalStateException("INVALID_TASK_RESULT");
                chars += answer.length();
                answers.add(answer);
                completed = true;
            } finally {
                transport.responses().clear();
                sink.emit(session, "span.agent.end", run, reply, member, event.deepCopy()
                        .put("status", asking ? "clarify" : completed ? "succeeded" : "failed"));
            }
        }
        return stage("orchestration", "aggregate", null, null,
                () -> reply(roles.aggregate(input, List.copyOf(answers), preview)));
    }

    // Tools are proposals until the decision stage selects one exact, already-validated
    // call. A rejected proposal is never exposed to the SDK and has no side effect.
    CompletionResult choose(String task, CompletionResult proposed, String member, String instance)
            throws Exception {
        var calls = proposed.toolCalls();
        if (calls.isEmpty()) return proposed;
        var candidates = new LinkedHashMap<String, ToolCall>();
        var identities = new HashSet<String>();
        for (int i = 0; i < calls.size(); i++) {
            var call = calls.get(i);
            if (call.id() == null || call.id().isBlank() || !identities.add(call.id())
                    || !JSON.readTree(call.argumentsJson()).isObject())
                throw new SecurityException();
            candidates.put("call_" + (i + 1) + "_" + call.name(), call);
        }
        var names = new ArrayList<>(candidates.keySet());
        names.add(RETHINK);
        String decision = stage("decision", "action", member, instance, () -> {
            String choice = roles.action(task, List.copyOf(names));
            if (!CLARIFY.equals(choice) && !names.contains(choice)) throw new SecurityException();
            return choice;
        });
        if (CLARIFY.equals(decision)) {
            asking = true;
            return reply(roles.clarification());
        }
        if (RETHINK.equals(decision)) return null;
        return new CompletionResult("", "", List.of(candidates.get(decision)), "tool_calls");
    }

    private <T> T stage(String role, String purpose, String member, String instance, Stage<T> action)
            throws Exception {
        check();
        var event = metadata.deepCopy().put("request_id", UUID.randomUUID().toString())
                .put("purpose", purpose).put("model_role", role);
        if ("decision".equals(role)) event.put("decision_type", binding.decisionType());
        if (member != null) event.put("member_key", member);
        if (instance != null) event.put("member_instance_id", instance).put("parent_span_id", instance);
        sink.emit(session, "span.model_request_start", run, reply, member, event);
        var end = event.deepCopy();
        try {
            T value = action.run();
            check();
            end.put("status", "succeeded");
            if ("decision".equals(role) && value instanceof String choice) end.put("selection", choice);
            return value;
        } catch (Exception rejected) {
            failure = "decision".equals(role) ? "ROUTE_DECISION_FAILED" : "ORCHESTRATION_FAILED";
            end.put("status", "failed");
            throw rejected;
        } finally {
            sink.emit(session, "span.model_request_end", run, reply, member, end);
        }
    }
}
