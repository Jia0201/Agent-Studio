package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;

import io.agentstudio.platform.persistence.ConfigurationStore;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.*;

/**
 * Static analysis only. Uploaded scripts are stdin data to a pinned trusted parser, never programs.
 */
public final class SkillWorkspaceChecks {
    private static final Pattern MARKDOWN_LINK = Pattern.compile("!?\\[[^\\]]*\\]\\(([^\\s)]+)(?:\\s+[^)]*)?\\)");
    private static final Pattern MARKDOWN_HEADING = Pattern.compile("^(#{1,6})\\s+.*");
    private static final Pattern MARKDOWN_REFERENCE = Pattern.compile("^\\s{0,3}\\[[^\\]]+\\]:\\s*(\\S+)");
    static final String RUFF_VERSION = "0.14.3";
    private final Path ruff;
    private final Set<String> injectedBuiltins;
    private final boolean runtimeAttachments;
    private final Semaphore slots = new Semaphore(2);
    private volatile boolean verified;

    SkillWorkspaceChecks(Path ruff, Set<String> builtins) {
        this(ruff, builtins, false);
    }

    public SkillWorkspaceChecks(Path ruff, Set<String> builtins, boolean runtimeAttachments) {
        this.runtimeAttachments = runtimeAttachments;
        this.ruff = ruff == null ? null : ruff.toAbsolutePath().normalize();
        for (String name : builtins)
            if (!name.matches("[a-zA-Z_][a-zA-Z0-9_]{0,79}"))
                throw new IllegalArgumentException("Invalid injected builtin");
        injectedBuiltins = Set.copyOf(builtins);
    }

    JsonNode capabilities() {
        return capabilities(false);
    }

    JsonNode capabilities(boolean sandboxConfigured) {
        return ConfigurationStore.JSON.valueToTree(
                Map.of(
                        "unifiedSkills", true,
                        "binaryUpload",
                        true,
                        "zipImport",
                        true,
                        "staticPython",
                        ruff == null ? "not_configured" : "configured",
                        "scriptExecution",
                        sandboxConfigured, // Configuration only. Approval and node health are per run.
                        "runtimeAttachments",
                        runtimeAttachments));
    }

    static void issue(
            ArrayNode issues,
            String path,
            int line,
            int column,
            String rule,
            String severity,
            String message) {
        if (issues.size() >= 1000) {
            issues.remove(999);
            issues.addObject()
                    .put("path", path)
                    .put("line", line)
                    .put("column", column)
                    .put("rule", "VALIDATION_DIAGNOSTIC_LIMIT")
                    .put("severity", "error")
                    .put("message", "问题数量超过检查上限，请先修复已列问题后重新校验");
            return;
        }
        issues.addObject()
                .put("path", path)
                .put("line", line)
                .put("column", column)
                .put("rule", rule)
                .put("severity", severity)
                .put("message", message);
    }

    ObjectNode validate(JsonNode document, String digest) {
        var out =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("contentDigest", digest)
                        .put("ruleSet", "studio-skill/1")
                        .put("ruffVersion", RUFF_VERSION);
        var issues = out.putArray("issues");
        var files = new LinkedHashMap<String, JsonNode>();
        document.path("files").forEach(f -> files.put(f.path("path").asText(), f));
        if (!files.containsKey("SKILL.md"))
            issue(issues, "SKILL.md", 1, 1, "SKILL_REQUIRED", "error", "缺少 SKILL.md");
        String name = document.path("name").asText();
        if (runtimeAttachments && name.matches("[A-Za-z][A-Za-z0-9_-]{0,79}"))
            try {
                SkillRuntimeFiles.path(name);
            } catch (ConfigurationStore.Failure reserved) {
                issue(
                        issues,
                        "SKILL.md",
                        1,
                        1,
                        "SKILL_OFFICIAL_NAME_RESERVED",
                        "error",
                        "该名称为执行服务保留目录名，请修改 Skill 名称");
            }
        for (var file : files.entrySet()) {
            String path = file.getKey();
            if (runtimeAttachments)
                try {
                    SkillRuntimeFiles.path(path);
                } catch (ConfigurationStore.Failure reserved) {
                    issue(
                            issues,
                            path,
                            1,
                            1,
                            "SKILL_OFFICIAL_PATH_RESERVED",
                            "error",
                            "该路径无法进入执行服务的发布包，请重命名文件或目录");
                }
            if (!path.endsWith(".md") && !path.endsWith(".py")) continue;
            String text;
            try {
                text = SkillWorkspaceFiles.text(SkillWorkspaceFiles.bytes(file.getValue()));
            } catch (ConfigurationStore.Failure invalid) {
                issue(issues, path, 1, 1, "UTF8_REQUIRED", "error", "代码与 Markdown 文件需要 UTF-8 编码");
                continue;
            }
            if (path.equals("SKILL.md") && (text.isBlank() || text.length() > 50000))
                issue(
                        issues,
                        path,
                        1,
                        1,
                        "SKILL_INSTRUCTIONS_REQUIRED",
                        "error",
                        "Skill 说明需要 1 至 50000 个字符");
            if (path.endsWith(".md")) markdown(path, text, files.keySet(), issues);
            if (path.endsWith(".py")) {
                String target = document.path("pythonTarget").asText("py312");
                if (!target.matches("py3(7|8|9|10|11|12|13|14)")) {
                    issue(issues, path, 1, 1, "PYTHON_TARGET_REQUIRED", "error", "请选择目标 Python 版本");
                    continue;
                }
                try {
                    checkPython(path, text, target, issues);
                } catch (Exception unavailable) {
                    issue(
                            issues,
                            path,
                            1,
                            1,
                            "PYTHON_CHECK_UNAVAILABLE",
                            "error",
                            "Python 静态检查工具不可用或超过限制");
                }
            }
        }
        if (document.hasNonNull("entrypoint") && !document.path("entrypoint").asText().isBlank()) {
            String entry = document.path("entrypoint").asText();
            if (!entry.endsWith(".py") || !files.containsKey(entry))
                issue(
                        issues,
                        entry,
                        1,
                        1,
                        "PYTHON_ENTRY_REQUIRED",
                        "error",
                        "请选择包内存在的 Python 脚本");
        }
        boolean valid = true;
        for (var i : issues) if (i.path("severity").asText().equals("error")) valid = false;
        out.put("valid", valid).put("runtimeVerified", false);
        return out;
    }

    private void markdown(String path, String text, Set<String> files, ArrayNode issues) {
        String[] lines = text.split("\n", -1);
        int previous = 0;
        boolean fenced = false;
        String marker = "";
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i], trim = line.stripLeading();
            if (trim.startsWith("```") || trim.startsWith("~~~")) {
                String current = trim.substring(0, 3);
                if (!fenced) {
                    fenced = true;
                    marker = current;
                    if (trim.substring(3).isBlank())
                        issue(issues, path, i + 1, 1, "MD040", "warning", "建议为代码块注明语言");
                } else if (current.equals(marker)) fenced = false;
                continue;
            }
            if (fenced) continue;
            var heading = MARKDOWN_HEADING.matcher(line);
            if (heading.matches()) {
                int level = heading.group(1).length();
                if (previous > 0 && level > previous + 1)
                    issue(issues, path, i + 1, 1, "MD001", "warning", "标题层级不宜跳级");
                previous = level;
            }
            if (line.endsWith(" ") || line.endsWith("\t"))
                issue(issues, path, i + 1, line.length(), "MD009", "warning", "行末包含空白");
            if (line.startsWith("\t"))
                issue(issues, path, i + 1, 1, "MD010", "warning", "建议使用空格缩进");
            String references = withoutInlineCode(line);
            var referenceDefinition =
                    MARKDOWN_REFERENCE.matcher(references);
            if (referenceDefinition.find()) references = "[](" + referenceDefinition.group(1) + ")";
            var refs = MARKDOWN_LINK.matcher(references);
            while (refs.find()) {
                String ref = refs.group(1);
                if (ref.startsWith("#") || ref.matches("(?i)^[a-z][a-z0-9+.-]*:.*")) continue;
                String decoded;
                try {
                    decoded =
                            java.net.URLDecoder.decode(
                                    ref.split("[#?]", 2)[0].replace("+", "%2B"),
                                    StandardCharsets.UTF_8);
                } catch (Exception bad) {
                    issue(
                            issues,
                            path,
                            i + 1,
                            refs.start() + 1,
                            "SKILL_REFERENCE_INVALID",
                            "error",
                            "包内引用路径无效");
                    continue;
                }
                if (decoded.isEmpty()) continue;
                try {
                    Path parent = Path.of(path).getParent();
                    String target =
                            (parent == null ? Path.of(decoded) : parent.resolve(decoded))
                                    .normalize()
                                    .toString()
                                    .replace('\\', '/');
                    if (decoded.startsWith("/")
                            || target.startsWith("../")
                            || !files.contains(target))
                        issue(
                                issues,
                                path,
                                i + 1,
                                refs.start() + 1,
                                "SKILL_REFERENCE_MISSING",
                                "error",
                                "包内资源不存在：" + decoded);
                    else if (!runtimeAttachments
                            && path.equals("SKILL.md")
                            && !target.equals("SKILL.md") && !target.endsWith(".py"))
                        issue(
                                issues,
                                path,
                                i + 1,
                                refs.start() + 1,
                                "SKILL_RUNTIME_ATTACHMENT_UNAVAILABLE",
                                "error",
                                "附件已保存，但当前执行服务尚不能读取此引用：" + decoded);
                } catch (Exception bad) {
                    issue(
                            issues,
                            path,
                            i + 1,
                            refs.start() + 1,
                            "SKILL_REFERENCE_INVALID",
                            "error",
                            "包内引用路径无效");
                }
            }
        }
        if (fenced)
            issue(
                    issues,
                    path,
                    Math.max(1, lines.length),
                    1,
                    "MD_FENCE_UNCLOSED",
                    "warning",
                    "代码块尚未闭合");
    }

    static String withoutInlineCode(String line) {
        char[] masked = line.toCharArray();
        for (int start = 0; start < line.length(); start++) {
            if (line.charAt(start) != '`') continue;
            int width = 1;
            while (start + width < line.length() && line.charAt(start + width) == '`') width++;
            int end = start + width;
            boolean found = false;
            while (end < line.length()) {
                if (line.charAt(end) != '`') {
                    end++;
                    continue;
                }
                int run = 1;
                while (end + run < line.length() && line.charAt(end + run) == '`') run++;
                if (run == width) {
                    Arrays.fill(masked, start, end + run, ' ');
                    start = end + run - 1;
                    found = true;
                    break;
                }
                end += run;
            }
            if (!found) start += width - 1;
        }
        return new String(masked);
    }

    private synchronized void verify() throws Exception {
        if (verified) return;
        if (ruff == null || !Files.isRegularFile(ruff) || !Files.isExecutable(ruff))
            throw fail(503, "PYTHON_CHECK_NOT_CONFIGURED");
        var result = process(List.of("--version"), "");
        if (result.exit() != 0 || !result.out().strip().equals("ruff " + RUFF_VERSION))
            throw fail(503, "PYTHON_CHECK_VERSION_MISMATCH");
        verified = true;
    }

    private record Output(int exit, String out) {}

    private Output process(List<String> args, String input) throws Exception {
        if (!slots.tryAcquire(1, TimeUnit.SECONDS)) throw fail(429, "SKILL_VALIDATOR_BUSY");
        try {
            Path dir = null;
            Process child = null;
            try {
                dir = Files.createTempDirectory("studio-skill-check-");
                Path in = dir.resolve("input"), out = dir.resolve("output"), err = dir.resolve("error");
                Files.writeString(in, input, StandardCharsets.UTF_8);
                var cmd = new ArrayList<String>();
                cmd.add(ruff.toString());
                cmd.addAll(args);
                var b =
                        new ProcessBuilder(cmd)
                                .directory(dir.toFile())
                                .redirectInput(in.toFile())
                                .redirectOutput(out.toFile())
                                .redirectError(err.toFile());
                b.environment().clear();
                b.environment().put("LANG", "C.UTF-8");
                child = b.start();
                if (!child.waitFor(5, TimeUnit.SECONDS)) throw fail(504, "SKILL_VALIDATOR_TIMEOUT");
                if (Files.size(out) > 4194304 || Files.size(err) > 1048576)
                    throw fail(413, "SKILL_VALIDATOR_OUTPUT_LIMIT");
                return new Output(child.exitValue(), Files.readString(out, StandardCharsets.UTF_8));
            } finally {
                if (child != null && child.isAlive()) {
                    child.descendants().forEach(ProcessHandle::destroyForcibly);
                    child.destroyForcibly();
                    try {
                        child.waitFor(1, TimeUnit.SECONDS);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                }
                if (dir != null) {
                    try (var entries = Files.list(dir)) {
                        for (var p : entries.toList()) Files.deleteIfExists(p);
                    } catch (IOException ignored) {
                    }
                    try {
                        Files.deleteIfExists(dir);
                    } catch (IOException ignored) {
                    }
                }
            }
        } finally {
            slots.release();
        }
    }

    private List<String> arguments(String command, String path, String target) {
        var args =
                new ArrayList<String>(
                        List.of(
                                command,
                                "--isolated",
                                "--no-cache",
                                "--target-version",
                                target,
                                "--stdin-filename",
                                path));
        if (command.equals("check")) {
            args.addAll(
                    List.of(
                            "--output-format",
                            "json",
                            "--select",
                            "E4,E7,E9,F",
                            "--no-fix",
                            "--ignore-noqa"));
            if (!injectedBuiltins.isEmpty())
                args.addAll(
                        List.of(
                                "--config",
                                "builtins = ["
                                        + injectedBuiltins.stream()
                                                .sorted()
                                                .map(n -> "\"" + n + "\"")
                                                .collect(java.util.stream.Collectors.joining(","))
                                        + "]"));
        }
        args.add("-");
        return args;
    }

    private void checkPython(String path, String text, String target, ArrayNode issues)
            throws Exception {
        verify();
        var output = process(arguments("check", path, target), text);
        if (output.exit() != 0 && output.exit() != 1) throw fail(503, "PYTHON_CHECK_FAILED");
        var parsed = ConfigurationStore.JSON.readTree(output.out());
        if (!parsed.isArray()) throw fail(503, "PYTHON_CHECK_FAILED");
        for (var item : parsed) {
            String code = item.path("code").asText("PY_SYNTAX");
            boolean error =
                    code.equals("PY_SYNTAX")
                            || code.equals("invalid-syntax")
                            || code.startsWith("E9")
                            || Set.of(
                                            "F821", "F822", "F823", "F831", "F701", "F702", "F704",
                                            "F706", "F707", "F722")
                                    .contains(code);
            issue(
                    issues,
                    path,
                    item.at("/location/row").asInt(1),
                    item.at("/location/column").asInt(1),
                    code,
                    error ? "error" : "warning",
                    item.path("message").asText());
        }
    }

    JsonNode format(JsonNode document, String digest, String path) throws Exception {
        SkillPackagesApi.path(path);
        JsonNode found = null;
        for (var file : document.path("files"))
            if (file.path("path").asText().equals(path)) found = file;
        if (found == null) throw fail(404, "SKILL_FILE_NOT_FOUND");
        if (!path.endsWith(".py")) throw fail(422, "SKILL_FORMAT_LANGUAGE_UNSUPPORTED");
        String target = document.path("pythonTarget").asText("py312");
        if (!target.matches("py3(7|8|9|10|11|12|13|14)")) throw fail(400, "PYTHON_TARGET_REQUIRED");
        String before = SkillWorkspaceFiles.text(SkillWorkspaceFiles.bytes(found));
        verify();
        var formatted = process(arguments("format", path, target), before);
        if (formatted.exit() != 0) throw fail(422, "PYTHON_FORMAT_FAILED");
        var out =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("path", path)
                        .put("contentDigest", digest)
                        .put("before", before)
                        .put("after", formatted.out())
                        .put("changed", !before.equals(formatted.out()))
                        .put("ruffVersion", RUFF_VERSION)
                        .put("applied", false);
        out.put(
                "diff",
                "--- "
                        + path
                        + "\n+++ "
                        + path
                        + " (candidate)\n"
                        + lines(before, "-")
                        + lines(formatted.out(), "+"));
        return out;
    }

    private static String lines(String value, String prefix) {
        return value.lines()
                .map(line -> prefix + line + "\n")
                .collect(java.util.stream.Collectors.joining());
    }
}
