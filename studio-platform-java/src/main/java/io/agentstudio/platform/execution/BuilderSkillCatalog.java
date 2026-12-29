package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.fasterxml.jackson.databind.node.ArrayNode;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Classpath assets only. These are never created or resolved in a user's resource catalog. */
public enum BuilderSkillCatalog {
    HOME("agent-builder", "Agent 创建助手",
            new Bundle("agent-builder-workflow", "Agent 创建工作流规范",
            "拆解需求，检索空间能力，选择执行方式和协作结构，判断资源归属、挂载条件与缺口。",
            "references/platform-capabilities.md", null),
            new Bundle("agent-prompt-design", "智能体提示词设计",
                    "编写或完善单智能体、团队主智能体的提示词和成员职责。",
                    "references/examples.md", null)),
    SKILL("skill-builder", "Skill 创建助手",
            new Bundle("skill-creator", "Skill 创建规范",
                    "从实际需求提炼触发条件、文件结构、脚本接口和迭代规则。",
                    "references/skill-package.md",
                    new Source("openai/skills", "49f948faa9258a0c61caceaf225e179651397431",
                            "skills/.system/skill-creator", "Apache-2.0"), "references/upstream-SKILL.md"),
            new Bundle("verification-before-completion", "脚本与执行验证",
                    "核对脚本输入输出、沙箱限制、异常用例和本次执行证据。",
                    "references/sandbox-checks.md",
                    new Source("obra/superpowers", "522986dabe61efd8bee711a6ffe30df679cf6195",
                            "skills/verification-before-completion", "MIT"), "references/upstream-SKILL.md")),
    CARD("a2ui-builder", "卡片设计助手",
            new Bundle("card-ui-design", "视觉设计与配色",
                    "从业务目标和参考图提取视觉层次，自由选择主色、对比色与字体层级。",
                    "references/palette.md",
                    new Source("anthropics/skills", "719bc4d770751e89b8937629f83a2f87bcdef070",
                            "skills/frontend-design", "Apache-2.0")),
            new Bundle("card-layout", "信息布局与数据配比",
                    "按阅读顺序组织分区，处理图文主次、指标密度和双列比例。",
                    "references/layout.md",
                    new Source("pbakaus/impeccable", "db524262c0fb5816e768eb54929d5ff7bcd0b143",
                            "plugin/skills/impeccable/reference", "Apache-2.0")),
            new Bundle("card-h5-adapt", "H5 窄屏与触控适配",
                    "检查手机上长文本、数字、表单和触控操作的可读性与空间。",
                    "references/mobile.md",
                    new Source("pbakaus/impeccable", "db524262c0fb5816e768eb54929d5ff7bcd0b143",
                            "plugin/skills/impeccable/reference", "Apache-2.0")),
            new Bundle("card-a2ui-compose", "A2UI 结构与交互配置",
                    "把功能需求转成组件树、数据路径和事件，保留修改前的有效绑定。",
                    "references/bindings.md",
                    new Source("a2ui-project/a2ui", "dcc9f1820f6daacb2b8cd78ef2aa630c7f517651",
                            "skills/a2ui", "Apache-2.0")),
            new Bundle("card-code-quality", "代码规范与生成自检",
                    "检查 JSONL 格式、组件引用、数据一致性和继续调整时的回归风险。",
                    "references/review.md",
                    new Source("addyosmani/agent-skills", "702dac3bb2282d8c88c003acb15070e21331cd08",
                            "skills/code-review-and-quality", "MIT")));

    private record Source(String repository, String revision, String directory, String license) {
        String url() {
            return "https://github.com/" + repository + "/tree/" + revision + "/" + directory;
        }
    }

    private record Bundle(String id, String title, String description, String referencePath, Source source,
            String... extraFiles) {
        String prefix() {
            return "skills/" + id + "/";
        }

        List<String> paths() {
            var paths = new java.util.ArrayList<>(List.of("SKILL.md", referencePath));
            Collections.addAll(paths, extraFiles);
            if (source != null) paths.add("LICENSE.txt");
            return paths;
        }
    }

    private final String id;
    private final String displayName;
    private final List<Bundle> bundles;
    private final Map<String, String> files;

    BuilderSkillCatalog(String id, String displayName, Bundle... items) {
        this.id = id;
        this.displayName = displayName;
        bundles = List.of(items);
        files = loadPackage();
    }

    // Never publish a partial package or fail class initialization for unrelated builders.
    private Map<String, String> loadPackage() {
        var contents = new LinkedHashMap<String, String>();
        try {
            for (var bundle : bundles) {
                if (!"agent-builder".equals(id) && bundle.source == null)
                    throw new IOException("Missing built-in skill revision");
                String base = "/builtin-skills/" + id + "/" + ("agent-builder-workflow".equals(bundle.id) ? "" : bundle.id + "/");
                for (String path : bundle.paths()) {
                    String content = loadResource(base + path);
                    if (content.isBlank() || contents.putIfAbsent(bundle.prefix() + path, content) != null)
                        throw new IOException("Incomplete built-in skill");
                    if (path.equals("SKILL.md") && !content.startsWith("---\nname: " + bundle.id + "\n"))
                        throw new IOException("Mismatched built-in skill name");
                }
            }
        } catch (IOException failure) {
            org.slf4j.LoggerFactory.getLogger(BuilderSkillCatalog.class)
                    .error("builder_skill_unavailable builder={}", id);
            return Map.of();
        }
        return Collections.unmodifiableMap(contents);
    }

    public String id() {
        return id;
    }

    public String displayName() {
        return displayName;
    }

    public boolean available() {
        return !files.isEmpty();
    }

    private void requireAvailable() {
        if (!available()) throw fail(503, "BUILDER_SKILLS_UNAVAILABLE");
    }

    public Map<String, String> definitionFiles() {
        requireAvailable();
        return files;
    }

    /** The loader sees only pinned packages, never a file path provided by the client. */
    ArrayNode runtimeSkills() {
        requireAvailable();
        var skills = JSON.createArrayNode();
        for (var bundle : bundles) {
            skills.addObject().put("type", "workspace").put("name", bundle.id)
                    .put("id", bundle.id).put("version", bundle.source == null
                            ? BuiltinAgent.AGENT.version()
                            : bundle.source.revision);
        }
        return skills;
    }

    private String instructions(Bundle bundle) {
        return stripFrontmatter(files.get(bundle.prefix() + "SKILL.md")).strip();
    }

    public ArrayNode builtinSkillsMetadata() {
        requireAvailable();
        var skills = JSON.createArrayNode();
        for (var bundle : bundles) {
            var item = skills.addObject().put("id", bundle.id).put("name", bundle.title)
                    .put("description", bundle.description).put("instructions", instructions(bundle));
            item.set("files", JSON.valueToTree(bundle.paths()));
            var source = bundle.source;
            if (source != null) item.put("sourceUrl", source.url())
                    .put("revision", source.revision).put("license", source.license);
        }
        return skills;
    }

    // The home assistant discovers the mounted instructions through the native Skill reader.
    public String compiledPrompt(String protocolPrompt) {
        requireAvailable();
        var prompt = new StringBuilder(protocolPrompt.strip());
        for (var bundle : bundles) {
            prompt.append("\n\n[已挂载内置 Skill：").append(bundle.id).append("]\n");
            if (this == HOME) {
                prompt.append(bundle.description).append(" 参考文件：").append(bundle.referencePath);
            } else {
                prompt.append(instructions(bundle));
            }
        }
        return prompt.append('\n').toString();
    }

    private static String stripFrontmatter(String markdown) {
        if (!markdown.startsWith("---\n")) return markdown;
        int end = markdown.indexOf("\n---\n", 4);
        return end < 0 ? markdown : markdown.substring(end + 5).strip();
    }

    private static String loadResource(String path) throws IOException {
        try (InputStream stream = BuilderSkillCatalog.class.getResourceAsStream(path)) {
            if (stream == null) throw new IOException("Missing built-in skill resource");
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
        }
    }
}
