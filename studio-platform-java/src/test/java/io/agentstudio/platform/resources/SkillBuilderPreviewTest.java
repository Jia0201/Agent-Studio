package io.agentstudio.platform.resources;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;

import org.junit.jupiter.api.Test;

class SkillBuilderPreviewTest {
    @Test
    void aPartialCredentialNeverEscapesInAnEarlierFrame() {
        String value = "x".repeat(20);
        for (String marker : List.of("sk-" + value, "ghp_" + value, "Bearer " + value,
                "api_key = " + value, "Access-Token\": \"" + value, "CLIENT secret: " + value,
                "密码：" + value, "密钥=" + value, "PASSWORD = " + value,
                "-----BEGIN " + "RSA PRIVATE KEY" + "-".repeat(5))) {
            var out = new StringBuilder();
            var guard = SkillBuilderProposal.safePreview(out::append);
            guard.accept("创建文件 ");
            for (int i = 0; i < marker.length(); i++) guard.accept(marker.substring(i, i + 1));
            guard.accept("这段内容也不再发送");
            assertEquals("创建文件 ", out.toString());
        }
    }

    @Test
    void ordinaryReplyStreamsAsSoonAsTheAmbiguityClears() {
        assertNull(SkillBuilderProposal.safePreview(null));
        var out = new StringBuilder();
        var guard = SkillBuilderProposal.safePreview(out::append);
        guard.accept("正在创建 ");
        assertEquals("正在创建 ", out.toString());
        guard.accept("SK");
        guard.accept("ILL.md，");
        assertEquals("正在创建 SKILL.md，", out.toString());
        guard.accept("请确认后再发布。");
        assertEquals("正在创建 SKILL.md，请确认后再发布。", out.toString());
    }
}
