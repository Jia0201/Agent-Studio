package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentstudio.contracts.KnowledgeProtocol;
import io.agentstudio.knowledge.KnowledgeSupport;
import io.agentstudio.knowledge.elastic.KnowledgeElastic;
import io.agentstudio.knowledge.service.KnowledgeOperations;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.knowledge.KnowledgeModels;
import io.agentstudio.platform.knowledge.KnowledgeService;

import java.util.Map;
import java.util.concurrent.Executor;

/** Only the integration-test classpath includes the peer. No listener or live credentials. */
final class KnowledgePeer {
    private KnowledgePeer() {}

    private static JsonNode wire(JsonNode value) throws Exception {
        var json = KnowledgeSupport.JSON;
        return json.readTree(json.writeValueAsBytes(value));
    }

    static KnowledgeService create(Resources resources, SkillPackagesApi.Blobs blobs, KnowledgeScripts scripts) {
        return new KnowledgeService(resources, blobs, scripts, KnowledgeModels.platform(resources),
                local(KnowledgeElastic.platform(Map.of()), Runnable::run));
    }

    static KnowledgeProtocol.Client<WorkspacePrincipal> local(KnowledgeElastic elastic, Executor executor) {
        var peer = new KnowledgeOperations(elastic, executor);
        return (action, actor, input, callback) -> {
            try {
                KnowledgeProtocol.Callback bridge = callback == null ? null
                        : (op, data) -> wire(callback.call(op, wire(data)));
                if (action.equals("record") || action.equals("recalls"))
                    return wire(peer.handle(action,actor.tenantId(),actor.workspaceId(),actor.userId(),wire(input)));
                return wire(peer.run(action, actor.tenantId(), action.equals("parse") ? input : wire(input), bridge));
            } catch (KnowledgeSupport.Failure error) {
                throw fail(error.status, error.getMessage());
            }
        };
    }
}
