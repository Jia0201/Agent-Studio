package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;

import io.agentstudio.platform.identity.Accounts;

import java.util.UUID;
import java.util.concurrent.Semaphore;

/** A controlled sandbox boundary. User code is never loaded into a platform test JVM. */
final class ToolTestSandbox {
    private ToolTestSandbox() {}

    static void install(Resources resources, Accounts.Actor actor, SkillExecution.Sandbox sandbox) {
        var policy = JSON.createObjectNode();
        String id = UUID.randomUUID().toString();
        policy.putObject("languagePolicies").put("python", id);
        var python = policy.putArray("policies").addObject()
                .put("id", id).put("tenantId", actor.tenantId()).put("workspaceId", actor.spaceId())
                .put("name", "python").put("image", "studio/python@sha256:" + "b".repeat(64))
                .put("timeoutSeconds", 60).put("maxOutputBytes", 100000);
        python.putObject("network").put("versionId", UUID.randomUUID().toString()).put("mode", "deny")
                .put("maxRequests", 0).put("maxResponseBytes", 1024).putArray("allowedHosts");
        resources.codeTools = new CodeToolRunner(new SkillScripts(policy), sandbox, new Semaphore(1));
    }
}
