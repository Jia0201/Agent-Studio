package io.agentstudio.agent.runtime.adk;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.adk.tools.BaseTool;
import com.google.adk.tools.ToolContext;
import com.google.genai.types.FunctionDeclaration;

import io.agentstudio.agent.runtime.spi.RuntimeAgentSpec;
import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient;
import io.agentstudio.agent.runtime.support.SkillCatalogSupport;
import io.reactivex.rxjava3.core.Single;

import java.util.Map;
import java.util.Optional;

/** Exposes Studio's read-only published instruction skills as a native Google ADK BaseTool. */
public final class StudioAdkSkillTool extends BaseTool {
    private static final ObjectMapper JSON = new ObjectMapper();

    private final RuntimeAgentSpec spec;
    private final FunctionDeclaration declaration;

    public StudioAdkSkillTool(RuntimeAgentSpec spec) {
        super(
                SkillCatalogSupport.LOAD_SKILL_TOOL_NAME,
                SkillCatalogSupport.toolDefinition(spec).description());
        this.spec = spec;
        OpenAiCompatibleClient.ToolDefinition def = SkillCatalogSupport.toolDefinition(spec);
        this.declaration =
                FunctionDeclaration.builder()
                        .name(def.name())
                        .description(def.description())
                        .parametersJsonSchema(JSON.convertValue(def.parametersSchema(), Map.class))
                        .build();
    }

    @Override
    public Optional<FunctionDeclaration> declaration() {
        return Optional.of(declaration);
    }

    @Override
    public Single<Map<String, Object>> runAsync(Map<String, Object> args, ToolContext toolContext) {
        return Single.fromCallable(
                () -> {
                    String content =
                            SkillCatalogSupport.loadSkill(spec, JSON.valueToTree(args));
                    return Map.of("status", "ok", "content", content);
                });
    }
}
