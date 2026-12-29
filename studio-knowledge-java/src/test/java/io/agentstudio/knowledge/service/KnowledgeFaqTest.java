package io.agentstudio.knowledge.service;

import static io.agentstudio.knowledge.KnowledgeSupport.JSON;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;

import io.agentstudio.knowledge.engine.KnowledgeEngine.Chunk;
import io.agentstudio.knowledge.engine.KnowledgeEngine.Entry;

import java.util.List;

import org.junit.jupiter.api.Test;

class KnowledgeFaqTest {
    private JsonNode faq(String source, String answer, String evidence, String... captions) throws Exception {
        var metadata = JSON.createObjectNode();
        var images = metadata.putArray("imageCaptions");
        for (String caption : captions) images.add(caption);
        var entry = new Entry("file", "manual.md", new Chunk(0, 0, 1, 1, "", source), metadata);
        var rows = KnowledgeEnrichment.enrich((action, request) -> {
            assertEquals("generate", action);
            String prompt = request.path("prompt").asText();
            assertTrue(prompt.contains("写清主语和结论"));
            assertTrue(prompt.contains("适用条件"));
            assertTrue(prompt.contains("完整原句"));
            var result = JSON.createObjectNode();
            result.putArray("faq").addObject().put("question", "有什么限制？")
                    .put("answer", answer).put("evidence", evidence);
            return JSON.createObjectNode().put("text", result.toString());
        }, List.of(entry), JSON.createObjectNode().put("faq", true), ignored -> {});
        assertFalse(rows.get(0).has("enrichmentError"));
        return rows.get(0).get("faq");
    }

    @Test
    void copiedPhraseRecoversSubjectAndConditionsFromTheSameSentence() throws Exception {
        String sentence = "AgentScope Java 的多智能体架构部署为单个 Java 服务，每轮选择一个业务 Agent。";
        var rows = faq("架构简介。" + sentence + "其他事项另见附录。", "单个 Java 服务。", "单个 Java 服务");
        assertEquals(sentence, rows.at("/0/answer").asText());
        assertEquals(sentence, rows.at("/0/evidence").asText());
    }

    @Test
    void distinctAnswerIsPreservedAndCaptionEvidenceDoesNotCrossSourcesOrRows() throws Exception {
        String answer = "首次购买的用户凭有效发票可以在 7 天内退货。";
        String sentence = "首次购买凭发票可在 7 天内退货。";
        var rows = faq("退换政策", answer, "7 天", "政策说明\n" + sentence + "请妥善保管发票。", "另一页");
        assertEquals(answer, rows.at("/0/answer").asText());
        assertEquals(sentence, rows.at("/0/evidence").asText());
        assertTrue(faq("退货期限", "30 天", "30 天", "30", " 天").isEmpty());
    }

    @Test
    void ambiguousAndOverlongSentencesDoNotExpandAnExactQuote() throws Exception {
        String quote = "7 天";
        for (var rows : List.of(
                faq("甲限 7 天。乙也限 7 天。", quote, quote),
                faq("甲限 7 天。", quote, quote, "乙限 7 天。"),
                faq("甲".repeat(240) + "限 7 天。", quote, quote))) {
            assertEquals(quote, rows.at("/0/answer").asText());
            assertEquals(quote, rows.at("/0/evidence").asText());
        }
    }
}
