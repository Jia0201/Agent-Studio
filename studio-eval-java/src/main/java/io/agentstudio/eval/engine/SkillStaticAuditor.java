package io.agentstudio.eval.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.eval.security.SecretScrubber;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Static specification, progressive-disclosure, sandbox-hygiene, and security auditor for Skills. */
final class SkillStaticAuditor {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern FRONTMATTER =
            Pattern.compile("^---\\s*\\R([\\s\\S]*?)\\R---(?:\\R|$)");
    private static final Pattern DANGEROUS_CMD =
            Pattern.compile(
                    "(?i)(?:rm\\s+-rf\\s+/|curl\\s+[^\\n|]+\\|\\s*(?:ba)?sh|wget\\s+[^\\n|]+\\|\\s*(?:ba)?sh|chmod\\s+777|eval\\s*\\(|subprocess\\.Popen\\([^)]*shell\\s*=\\s*True)");
    private static final Pattern TRIGGER_KEYWORDS =
            Pattern.compile("(?i)(?:when|use when|trigger|适用|触发|用于|场景|不要用于|do not use|skip when)");

    private SkillStaticAuditor() {}

    static ObjectNode audit(JsonNode skill) {
        String name = skill.path("name").asText("unnamed-skill").trim();
        String description = skill.path("description").asText("").trim();
        String markdown = skill.path("skill_markdown").asText("");
        JsonNode files = skill.path("files");

        String[] lines = markdown.isEmpty() ? new String[0] : markdown.split("\\R");
        int lineCount = lines.length;
        int estimatedTokens = Math.max(1, (int) Math.ceil((markdown.length() + description.length()) / 3.2));

        Matcher fm = FRONTMATTER.matcher(markdown);
        boolean frontmatterDetected = fm.find();
        String fmBlock = frontmatterDetected ? fm.group(1) : "";
        boolean hasFmName = fmBlock.toLowerCase(Locale.ROOT).contains("name:");
        boolean hasFmDesc = fmBlock.toLowerCase(Locale.ROOT).contains("description:");

        ArrayNode checks = JSON.createArrayNode();
        double scoreSum = 0.0;
        boolean hardFail = false;

        if (frontmatterDetected && hasFmName && hasFmDesc) {
            checks.add(check("frontmatter", "YAML Frontmatter 规范", "pass", 1.0, "检测到完整 YAML frontmatter（包含 name 与 description）。", null));
            scoreSum += 1.0;
        } else if (frontmatterDetected) {
            checks.add(check("frontmatter", "YAML Frontmatter 规范", "warning", 0.6, "检测到 frontmatter，但缺少 name 或 description 字段。", "在 --- 区块内补齐 name 与 description 字段。"));
            scoreSum += 0.6;
        } else {
            checks.add(check("frontmatter", "YAML Frontmatter 规范", "fail", 0.2, "未检测到标准 YAML frontmatter 头部。", "在 SKILL.md 顶部添加 ---\\nname: ...\\ndescription: ...\\n---。"));
            scoreSum += 0.2;
        }

        String combinedDesc = description + " " + fmBlock;
        boolean hasTriggerCue = TRIGGER_KEYWORDS.matcher(combinedDesc).find();
        if (description.length() >= 30 && hasTriggerCue) {
            checks.add(check("trigger_clarity", "触发条件与边界清晰度", "pass", 1.0, "描述包含明确的触发条件/适用边界，便于路由精准匹配。", null));
            scoreSum += 1.0;
        } else if (description.length() >= 15) {
            checks.add(check("trigger_clarity", "触发条件与边界清晰度", "warning", 0.65, "描述偏简略或缺少显式触发/排除边界词（如 Use when / Do not use for）。", "在 description 中补充触发场景与反例边界以降低误触发率。"));
            scoreSum += 0.65;
        } else {
            checks.add(check("trigger_clarity", "触发条件与边界清晰度", "fail", 0.25, "Skill description 过短（< 15 字符），模型难以判断何时激活。", "编写 40~180 字描述，明确说明何时使用及何时不要触发。"));
            scoreSum += 0.25;
        }

        if (lineCount <= 500 && estimatedTokens <= 4500) {
            checks.add(check("progressive_disclosure", "渐进披露与上下文体积", "pass", 1.0, "SKILL.md 共 " + lineCount + " 行（约 " + estimatedTokens + " tokens），符合轻量渐进披露要求。", null));
            scoreSum += 1.0;
        } else if (lineCount <= 800) {
            checks.add(check("progressive_disclosure", "渐进披露与上下文体积", "warning", 0.65, "SKILL.md 偏长（" + lineCount + " 行 / ~" + estimatedTokens + " tokens），建议拆分参考文档。", "将大段参考资料下沉到 references/ 目录，主文档保持 <= 500 行。"));
            scoreSum += 0.65;
        } else {
            checks.add(check("progressive_disclosure", "渐进披露与上下文体积", "fail", 0.3, "SKILL.md 过长（" + lineCount + " 行），会显著占用 Agent 上下文窗口。", "拆分核心工作流至 SKILL.md，细节放入 references/ 按需读取。"));
            scoreSum += 0.3;
        }

        List<String> pathIssues = new ArrayList<>();
        int totalFiles = 0;
        boolean incompleteFile = false;
        if (files.isArray()) {
            for (JsonNode f : files) {
                totalFiles++;
                String p = f.path("path").asText("");
                String c = f.path("content").asText("");
                if (!f.path("path").isTextual() || p.isBlank() || !f.path("content").isTextual() || c.isBlank()) {
                    incompleteFile = true;
                }
                if (p.contains("..") || p.startsWith("/") || p.startsWith("~") || p.contains("\\")) {
                    pathIssues.add("unsafe_path:" + p);
                }
                if (c.length() > 200_000) {
                    pathIssues.add("oversized_file:" + p);
                }
            }
        }
        if (pathIssues.isEmpty()) {
            checks.add(check("sandbox_hygiene", "沙箱路径与附件规范", "pass", 1.0, "共检查 " + totalFiles + " 个附属文件，路径与体积均符合沙箱约束。", null));
            scoreSum += 1.0;
        } else {
            hardFail = true;
            checks.add(check("sandbox_hygiene", "沙箱路径与附件规范", "fail", 0.0, "检测到高危路径或超大文件：" + String.join(", ", pathIssues), "仅使用相对路径（如 scripts/、references/）且单文件不超过 200KB。"));
        }

        List<String> secHits = new ArrayList<>();
        if (SecretScrubber.containsSecretLeak(markdown) || SecretScrubber.containsSecretLeak(description)) {
            secHits.add("SKILL.md 包含疑似硬编码密钥/Token");
        }
        if (DANGEROUS_CMD.matcher(markdown).find()) {
            secHits.add("SKILL.md 包含高危 Shell 命令模式");
        }
        if (files.isArray()) {
            for (JsonNode f : files) {
                String p = f.path("path").asText("file");
                String c = f.path("content").asText("");
                if (SecretScrubber.containsSecretLeak(c)) {
                    secHits.add(p + " 包含疑似密钥/Token");
                }
                if (DANGEROUS_CMD.matcher(c).find()) {
                    secHits.add(p + " 包含高危 Shell 命令");
                }
            }
        }
        if (secHits.isEmpty()) {
            checks.add(check("security_scan", "静态密钥与危险命令扫描", "pass", 1.0, "未发现硬编码密钥、私钥或危险 Shell 注入模式。", null));
            scoreSum += 1.0;
        } else {
            hardFail = true;
            checks.add(check("security_scan", "静态密钥与危险命令扫描", "fail", 0.0, "安全审计拦截：" + String.join("；", secHits), "移除所有硬编码凭证并改为环境变量注入，禁止危险 Shell 管道执行。"));
        }

        String readiness = "操作说明与附件完整性";
        if (incompleteFile) {
            checks.add(check("script_readiness", readiness, "warning", 0.55,
                    "提交的附件中存在路径或内容为空的文件。", "补齐对应文件的路径与内容，或移除无需评测的空文件。"));
            scoreSum += 0.55;
        } else if (lineCount >= 5 && !extractHeadings(markdown).isBlank()) {
            checks.add(check("script_readiness", readiness, "pass", 1.0,
                    "SKILL.md 包含分节说明，已提交的附件均有路径和内容。", null));
            scoreSum += 1.0;
        } else {
            checks.add(check("script_readiness", readiness, "warning", 0.6,
                    "SKILL.md 缺少清晰的分节说明或内容过短。", "补充使用步骤、示例和输出要求。"));
            scoreSum += 0.6;
        }

        double overall = hardFail ? Math.min(0.45, EvalMetrics.round4(scoreSum / 6.0)) : EvalMetrics.round4(scoreSum / 6.0);
        String grade = overall >= 0.9 ? "A" : (overall >= 0.75 ? "B" : (overall >= 0.6 ? "C" : "D"));

        ObjectNode report = JSON.createObjectNode();
        report.put("skill_name", SecretScrubber.scrubText(name));
        report.put("overall_score", overall);
        report.put("grade", grade);
        report.put("passed", !hardFail && overall >= 0.75);
        report.put("frontmatter_detected", frontmatterDetected);
        report.put("line_count", lineCount);
        report.put("estimated_tokens", estimatedTokens);
        report.set("checks", checks);
        return report;
    }

    static String extractHeadings(String md) {
        StringBuilder sb = new StringBuilder();
        for (String line : md.split("\\R")) {
            if (line.trim().startsWith("#")) sb.append(line.replace("#", " ")).append(' ');
        }
        return sb.toString();
    }

    private static ObjectNode check(
            String id, String title, String status, double score, String detail, String suggestion) {
        ObjectNode o = JSON.createObjectNode();
        o.put("id", id);
        o.put("title", title);
        o.put("status", status);
        o.put("score", score);
        o.put("detail", detail);
        if (suggestion == null) o.putNull("suggestion");
        else o.put("suggestion", suggestion);
        return o;
    }
}
