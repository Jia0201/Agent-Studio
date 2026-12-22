package io.agentstudio.platform.applications;

import static io.agentstudio.platform.persistence.Jdbc.fail;

import io.agentstudio.platform.execution.BuilderRunRecords;
import io.agentstudio.platform.execution.ExecutionLinks;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.resources.Resources;

import java.util.function.Consumer;

/** Skills and cards have independent server-owned AgentScope definitions. */
@FunctionalInterface
public interface SkillBuilderModel {
    String generate(Accounts.Actor actor, String deployment, String prompt, String context, String key)
            throws Exception;

    record Generation(String text, boolean observed) {}

    default String createCard(
            Accounts.Actor actor, String deployment, String prompt, String context, String key)
            throws Exception {
        return generate(actor, deployment, prompt, context, key);
    }

    default Generation createSkill(Accounts.Actor actor, String deployment, String prompt, String context,
            String key, String requestKey, Consumer<String> delta, BuilderRunRecords records) throws Exception {
        // A synchronous adapter has no runtime observations. Never invent any on its behalf.
        return new Generation(generate(actor, deployment, prompt, context, key), false);
    }

    static SkillBuilderModel agent(Resources resources, ExecutionLinks execution, boolean sandboxRequired) {
        return new SkillBuilderModel() {
            private BuilderCatalog catalog(Accounts.Actor actor, String deployment) throws Exception {
                if (sandboxRequired && (execution == null || !execution.isolatedSessions()))
                    throw fail(503, "BUILDER_SESSION_SANDBOX_UNAVAILABLE");
                if (execution == null) throw fail(503, "BUILDER_RUNTIME_UNAVAILABLE");
                var catalog = BuilderCatalog.modelsOnly(resources, actor);
                if (catalog.availableModel(deployment) == null) throw fail(409, "BUILDER_MODEL_UNAVAILABLE");
                return catalog;
            }

            @Override
            public String generate(Accounts.Actor actor, String deployment, String prompt, String context,
                    String key) throws Exception {
                catalog(actor, deployment);
                return execution.builderRuntime(resources).generate(actor, deployment, prompt, context, key).text();
            }

            @Override
            public String createCard(
                    Accounts.Actor actor, String deployment, String prompt, String context, String key)
                    throws Exception {
                catalog(actor, deployment);
                return execution.builderRuntime(resources)
                        .generateCard(actor, deployment, prompt, context, key).text();
            }

            @Override
            public Generation createSkill(Accounts.Actor actor, String deployment, String prompt, String context,
                    String key, String requestKey, Consumer<String> delta, BuilderRunRecords records) throws Exception {
                var catalog = catalog(actor, deployment);
                var storage = execution.scopedSessions() ? execution.sessionFiles() : null;
                if (storage != null) {
                    // A Chat tool loop cannot round-trip Responses reasoning items. For this protocol
                    // only, let the platform materialize a bounded text export after validation.
                    if (catalog.usesResponses(deployment)) {
                        prompt += """
                                只有用户明确需要独立下载附件时，才在 changes 之后额外增加顶层 downloads 数组。
                                例如 "downloads":[{"name":"examples.txt","text":"样例"}]。最多 8 个纯文本文件，每个至多 64 KiB。
                                这是当前的文本写入方式，由平台校验后生成附件。禁止调用其他工具或提供路径。
                                """;
                    } else {
                        records.skillFiles(requestKey);
                        prompt += "用户需要额外的可下载文档、示例数据或报告时，可通过 studio_write_text 创建独立文本附件。\n";
                    }
                    prompt += """
                            附件只使用简单文件名，禁止写入敏感信息。不得声称未成功创建的文件已生成。
                            Skill 包文件必须在 changes.files 中完整给出，下载附件不能替代包内的文件。
                            """;
                }
                var result = execution.builderRuntime(resources).generateSkill(actor, deployment, prompt, context, key, delta, records);
                if (storage != null && catalog.usesResponses(deployment))
                    records.skillExports(requestKey, storage, actor.principal(), result);
                return new Generation(result.text(), true);
            }
        };
    }
}
