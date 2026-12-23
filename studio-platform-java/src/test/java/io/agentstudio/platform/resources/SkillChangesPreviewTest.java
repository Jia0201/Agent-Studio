package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

class SkillChangesPreviewTest {
    private static final String FILES = ",\"changes\":{\"files\":[";
    private static final String START = FILES + "{\"path\":\"SKILL.md\",\"content\":\"";
    private static final String END = "\"}]}}";

    private static SkillBuilderProposal proposal() throws Exception {
        return SkillBuilderProposal.prepare(JSON.createObjectNode().put("input", "创建 Skill"), null);
    }

    private static ArrayNode preview(SkillBuilderProposal proposal, String... chunks) {
        var patches = JSON.createArrayNode();
        var preview = new SkillChangesPreview(proposal, patches::add);
        for (String chunk : chunks) preview.accept(chunk);
        return patches;
    }

    @Test
    void everySplitInsideEscapesUnicodeOrStructureReconstructsTheSameTwoFiles() throws Exception {
        var proposal = proposal();
        String tail = " , \n \"changes\" : {\"name\":\"校验\",\"description\":\"金额检查\","
                + "\"files\":["
                + "{\"path\":\"SKILL.md\",\"content\":\"请检查\\uD83D\\uDE00\\n\\\"金额\\\"\\\\SK\"},"
                + "{\"path\":\"scripts/main.py\",\"content\":\"print(\\\"金额\\\")\\n\"}]}}";
        var files = proposal.answer("{\"reply\":\"完成\"" + tail, "request").at("/document/files");
        assertEquals(2, files.size());
        for (int split = 0; split <= tail.length(); split++) {
            var patches = preview(proposal, tail.substring(0, split), tail.substring(split));
            assertEquals("校验", patches.at("/0/value").textValue());
            assertEquals("金额检查", patches.at("/1/value").textValue());
            var paths = new ArrayList<String>();
            var content = new StringBuilder();
            for (int i = 2; i < patches.size(); i++) {
                JsonNode patch = patches.get(i);
                String path = patch.path("path").textValue();
                assertEquals(3, patch.size());
                assertEquals(files.get(paths.size()).path("path").textValue(), path);
                content.append(patch.path("text").textValue());
                if (patch.path("complete").asBoolean()) {
                    assertEquals(SkillWorkspaceFiles.text(SkillWorkspaceFiles.bytes(files.get(paths.size()))),
                            content.toString(), "split at " + split);
                    content.setLength(0);
                    paths.add(path);
                }
            }
            assertEquals(List.of("SKILL.md", "scripts/main.py"), paths);
        }
    }

    @Test
    void legacyCategoryIsIgnoredInPreviewsAndCompletedDocuments() throws Exception {
        var proposal = proposal();
        for (String value : List.of("instruction", "script")) {
            String tail = ",\"changes\":{\"name\":\"订单\",\"skillType\":\"" + value + "\","
                    + "\"description\":\"核对金额\",\"files\":[{\"path\":\"SKILL.md\",\"content\":\"# 金额\"}]}}";
            var patches = preview(proposal, tail);
            assertEquals("name", patches.at("/0/field").asText());
            assertEquals("description", patches.at("/1/field").asText());
            assertEquals("SKILL.md", patches.at("/2/path").asText());
            assertTrue(patches.get(patches.size() - 1).path("complete").asBoolean());
            var doc = proposal.answer("{\"reply\":\"完成\"" + tail, "request").path("document");
            assertFalse(doc.has("skillType"));
            assertFalse(doc.has("entrypoint"));
        }
    }

    @Test
    void pathAndContentAreVisibleWhileTheStringIsStillOpen() throws Exception {
        var patches = JSON.createArrayNode();
        var preview = new SkillChangesPreview(proposal(), patches::add);
        preview.accept(FILES + "{\"path\":\"SKILL.md\"");
        assertEquals(1, patches.size());
        assertEquals("SKILL.md", patches.at("/0/path").textValue());
        assertEquals("", patches.at("/0/text").textValue());
        assertFalse(patches.at("/0/complete").asBoolean(true));
        preview.accept(",\"content\":\"# 校验\\n");
        assertEquals("# 校验\n", patches.at("/1/text").textValue());
        assertFalse(patches.at("/1/complete").asBoolean(true));
        preview.accept("x".repeat(8999) + " ");
        assertEquals(9000, patches.at("/2/text").textValue().length());
        preview.accept("SK");
        preview.accept(END);
        assertEquals("SK", patches.at("/3/text").textValue());
        assertTrue(patches.at("/3/complete").asBoolean());
    }

    @Test
    void credentialSplitAcrossEscapesAndIndividualDeltasNeverLeaksOrCompletes() throws Exception {
        var proposal = proposal();
        for (String marker : List.of("api\\u005fkey = ", "Bear\\u0065r ", "密码：", "sk-")) {
            var patches = JSON.createArrayNode();
            var preview = new SkillChangesPreview(proposal, patches::add);
            preview.accept(START + "# 校验\\n");
            String secret = marker + "x".repeat(24);
            for (int i = 0; i < secret.length(); i++) preview.accept(secret.substring(i, i + 1));
            preview.accept("后续内容" + END);
            assertEquals(2, patches.size());
            assertEquals("# 校验\n", patches.at("/1/text").textValue());
            for (var patch : patches) assertFalse(patch.get("complete").booleanValue());
        }
    }

    @Test
    void wrongRootUnknownFieldsAndNonScalarValuesCannotBecomePatches() throws Exception {
        var proposal = proposal();
        for (String invalid : List.of(
                ",\"tool\":{\"changes\":{\"name\":\"private\"}}",
                ",\"changes\":{\"policyVersionId\":\"private\"}",
                ",\"changes\":{\"name\":{\"name\":\"private\"}}",
                ",\"changes\":{\"name\":\"" + "名".repeat(121) + "\"}}",
                ",\"changes\":{\"description\":\"密码：" + "x".repeat(12) + "\"}",
                ",\"changes\":{\"skillType\":\"other\"}",
                ",\"changes\":{\"entrypoint\":\"scripts/main.py\"}",
                ",\"changes\":{\"entrypoint\":\"../hidden.py\"}",
                ",\"changes\":{\"files\":{\"path\":\"SKILL.md\"}}",
                FILES + "{\"content\":\"private\",\"path\":\"SKILL.md\"}]}",
                FILES + "{\"path\":{\"path\":\"SKILL.md\"}}]}",
                " ".repeat(65_537))) {
            assertTrue(preview(proposal, invalid, START + "never resume" + END).isEmpty());
        }
        for (String invalid : List.of("\\q", "\\uD800", "\\u0000", " ", "a".repeat(50_001))) {
            var patches = preview(proposal, START + invalid + END);
            assertEquals(1, patches.size());
            assertEquals("", patches.at("/0/text").textValue());
            assertFalse(patches.at("/0/complete").asBoolean(true));
        }
    }

    @Test
    void fileCannotCompleteBeforeTheClosingBraceOrAfterUnexpectedExtraFields() throws Exception {
        for (String extra : List.of("content", "path", "other")) {
            var patches = JSON.createArrayNode();
            var preview = new SkillChangesPreview(proposal(), patches::add);
            preview.accept(START + "first\"");
            assertEquals(1, patches.size());
            preview.accept(",\"" + extra + "\":\"private" + END);
            assertEquals(1, patches.size());
            assertEquals("", patches.at("/0/text").textValue());
            assertFalse(patches.at("/0/complete").asBoolean(true));
        }
    }

    @Test
    void rejectsReservedDuplicateAndUnseenDraftPathsBeforeExposingTheirContent() throws Exception {
        var draft = JSON.createObjectNode();
        draft.putArray("files").add(SkillWorkspaceFiles.file("assets/locked.md", new byte[] {(byte) 0xff}));
        var proposal = SkillBuilderProposal.prepare(JSON.createObjectNode().put("input", "更新"), draft);
        assertEquals(1, proposal.fileCount());
        for (String path : List.of("assets/locked.md", "/SKILL.md", "../SKILL.md", "logs/a.txt",
                "assets/a.exe", " SKILL.md", "a".repeat(241) + ".md")) {
            assertTrue(preview(proposal, FILES + "{\"path\":\"" + path + "\",\"content\":\"private" + END)
                    .isEmpty());
        }
        var duplicate = preview(proposal, START + "first\"},{\"path\":\"SKILL.md\",\"content\":\"private" + END);
        assertFalse(duplicate.toString().contains("private"));
        assertTrue(duplicate.toString().contains("first"));
        var repeatedField = preview(proposal, ",\"changes\":{\"name\":\"first\",\"name\":\"private\"}}");
        assertEquals(1, repeatedField.size());
        assertEquals("first", repeatedField.at("/0/value").textValue());
    }
}
