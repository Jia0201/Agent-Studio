package io.agentstudio.platform.applications;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import io.agentstudio.platform.identity.Accounts.Actor;

import org.junit.jupiter.api.Test;

import java.util.UUID;

class EvaluationContextTest {
    @Test
    void seedAndExpansionUseTheSameScopedConversationButNotTheClientIdentifier() {
        var actor = new Actor("u", "s", "t", "member", "member", false, "", "", "", "");
        var other = new Actor("u", "s2", "t", "member", "member", false, "", "", "", "");
        var request = JSON.createObjectNode().put("stage", "seed").put("deployment_id", "m1");
        assertNull(EvaluationAgent.generationConversation(actor, request));
        String editor = UUID.randomUUID().toString();
        request.put("conversation_id", editor);
        var conversation = EvaluationAgent.generationConversation(actor, request);
        assertNotEquals(editor, conversation);
        assertFalse(EvaluationAgent.generationContext(request).has("conversation_id"));
        request.put("stage", "expand").put("confirmed_seeds", true);
        assertEquals(conversation, EvaluationAgent.generationConversation(actor, request));
        assertNotEquals(conversation, EvaluationAgent.generationConversation(other, request));
        assertNotEquals(conversation, EvaluationAgent.generationConversation(actor, request.deepCopy().put("deployment_id", "m2")));
        assertNotEquals(conversation, EvaluationAgent.generationConversation(actor,
                request.deepCopy().put("conversation_id", UUID.randomUUID().toString())));
    }

    @Test
    void generationDoesNotInheritPreviousCasesOrRoutingDetails() {
        var request = JSON.createObjectNode().put("stage", "seed").put("deployment_id", "private")
                .put("scenario", "订单").put("criteria", "核实单号").put("count", 1);
        request.putArray("materials").addObject().put("name", "订单.md").put("content", "订单号必填");
        request.putArray("seeds").addObject().put("input", "单号在哪里？");
        var seed = EvaluationAgent.generationContext(request);
        assertFalse(seed.has("seeds"));
        assertFalse(seed.has("deployment_id"));
        assertEquals(request.get("materials"), seed.get("materials"));

        request.put("stage", "expand").put("confirmed_seeds", true);
        var expand = EvaluationAgent.generationContext(request);
        assertEquals(request.get("seeds"), expand.get("seeds"));
        assertFalse(expand.has("confirmed_seeds"));
        assertFalse(expand.has("deployment_id"));
    }

    @Test
    void judgeSeesOnlyThisSamplesEvidenceAndNoPassThreshold() {
        var plan = JSON.createObjectNode().put("scenario", "状态").put("criteria", "查单").put("threshold", 0.9);
        plan.putArray("seeds").addObject().put("input", "其他样本");
        var sample = JSON.createObjectNode().put("input", "订单状态？").put("expected_text", "请提供单号")
                .put("trajectory_match_mode", "ANY_ORDER").put("source_trace_id", "private");
        sample.putArray("expected_trajectory").addObject().put("name", "lookup");
        var transcript = JSON.createObjectNode().put("output_text", "请提供订单号").put("run_id", "private")
                .put("session_id", "private").put("version_label", "candidate");
        transcript.putArray("tool_calls").addObject().put("name", "lookup").put("status", "observed");
        var context = EvaluationAgent.judgeContext(plan, sample, transcript);
        assertEquals("ANY_ORDER", context.get("trajectory_match_mode").textValue());
        assertEquals(sample.get("expected_trajectory"), context.get("expected_trajectory"));
        assertEquals(transcript.get("tool_calls"), context.get("tool_calls"));
        assertEquals(transcript.get("output_text"), context.get("output_text"));
        assertFalse(context.has("threshold"));
        assertFalse(context.has("seeds"));
        assertFalse(context.has("source_trace_id"));
        assertFalse(context.has("session_id"));
        assertFalse(context.has("run_id"));
        assertFalse(context.has("version_label"));
    }
}
