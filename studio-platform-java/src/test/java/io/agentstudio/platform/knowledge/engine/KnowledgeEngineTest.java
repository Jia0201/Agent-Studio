package io.agentstudio.platform.knowledge.engine;

import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.platform.knowledge.engine.KnowledgeEngine.Chunk;
import io.agentstudio.platform.knowledge.engine.KnowledgeEngine.Entry;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

class KnowledgeEngineTest {
    private static Entry entry(String id, String text) {
        return new Entry(id, "policy.md", new Chunk(0, 0, 1, 1, "", text));
    }

    @Test
    void emptyAndMissingQueriesReturnNoInventedMatch() {
        assertTrue(new KnowledgeEngine(List.of()).search("退款", false, 5).isEmpty());
        assertTrue(new KnowledgeEngine(List.of()).search("退款", true, 5).isEmpty());
        var engine = new KnowledgeEngine(List.of(entry("a", "退货库存")));
        assertTrue(engine.search("员工薪酬", true, 5).isEmpty());
        assertTrue(engine.search("薪酬", false, 5).isEmpty());
        assertThrows(IllegalArgumentException.class, () -> engine.search("", false, 5));
        assertThrows(IllegalArgumentException.class, () -> engine.search("查询", false, 0));
        assertThrows(IllegalArgumentException.class, () -> engine.search("查询", false, 101));
        assertThrows(
                IllegalArgumentException.class, () -> engine.search("X".repeat(2049), false, 1));
        assertThrows(UnsupportedOperationException.class, () -> engine.entries().clear());
    }

    @Test
    void perDocumentBudgetsBoundTheCombinedIndex() {
        var a = entry("a", "普通商品退货需发票");
        var b = entry("b", "普通商品退货需发票和包装");
        var first = new KnowledgeEngine(List.of(a));
        var second = new KnowledgeEngine(List.of(b));
        var both = new KnowledgeEngine(List.of(a, b));
        assertTrue(both.termCount() < first.termCount() + second.termCount());
        assertEquals(first.postingCount() + second.postingCount(), both.postingCount());
        assertEquals(first.normalizedLength() + second.normalizedLength(), both.normalizedLength());
        assertTrue(both.termCount() > 0);
        assertTrue(both.postingCount() > 0);
        assertTrue(both.normalizedLength() > 0);
    }

    @Test
    void chineseBigramBm25AndExactMatchRankDeterministically() {
        var engine =
                new KnowledgeEngine(
                        List.of(
                                entry("b", "客户退货，需提供发票。"),
                                entry("a", "普通商品退货有条件。需申请退款。"),
                                entry("c", "国际物流不提供上门收件。")));
        var hits = engine.search("普通商品怎么退货", false, 10);
        assertEquals(2, hits.size());
        assertEquals("a", hits.get(0).entry().documentId());
        assertTrue(hits.get(0).bm25() > hits.get(1).bm25());
        assertEquals(1.0, hits.get(0).score(), 1e-9);
        assertFalse(hits.get(0).exact());
        assertTrue(engine.search("退货，需", true, 1).get(0).exact());
        assertEquals("b", engine.search("票", true, 1).get(0).entry().documentId());
        assertEquals(hits, engine.search("普通商品怎么退货", false, 10));
    }

    @Test
    void idsAndLiteralSymbolsAreNotRegularExpressions() {
        var engine =
                new KnowledgeEngine(
                        List.of(
                                entry("a", "编号 A-123    A-123   A-123"),
                                entry("b", "编号 Ａ-12 成本调整"),
                                entry("c", "命令 .*()")));
        var hits = engine.search("a-12", true, 3);
        assertEquals(1, hits.size());
        assertEquals("b", hits.get(0).entry().documentId());
        assertTrue(hits.get(0).exact());
        assertEquals(1, engine.search("A-12 规则", true, 3).size());
        assertTrue(engine.search("型号 A-1", true, 3).isEmpty());
        assertEquals(1, engine.search(".*()", true, 3).size());
    }

    @Test
    void comparisonsFindBothIdentifiersWithoutMixingInOtherModelsOrClauses() {
        var engine =
                new KnowledgeEngine(
                        List.of(
                                entry("a", "甲型号 T12，依据第12条退款。"),
                                entry("b", "乙型号 T15，依据第15条退款。"),
                                entry("c", "其他型号 T123，依据第123条退款。")));
        assertEquals(2, engine.search("比较 T12 与 T15 的退款条件", true, 5).size());
        assertEquals(1, engine.search("第12条退款", true, 5).size());
        assertTrue(engine.search("第1条退款", true, 5).isEmpty());
    }

    @Test
    void characterRouteRescuesSpacedOrReorderedTermsWithoutTokenOverlap() {
        var engine =
                new KnowledgeEngine(
                        List.of(
                                entry("a", "货物退回。"),
                                entry("b", "换、退、货办理。"),
                                entry("c", "产品说明".repeat(100) + "申请退 换 货" + "注意事项".repeat(40))));
        assertTrue(engine.search("退换货", false, 3).isEmpty());
        var hits = engine.search("退换货", true, 3);
        assertEquals(2, hits.size());
        var first = hits.get(0);
        assertEquals("c", first.entry().documentId());
        assertEquals(1, first.similarity(), 1e-9);
        assertEquals(0, first.lexicalRank());
        assertEquals(1, first.characterRank());
        assertEquals(.5, first.score(), 1e-9);
        assertEquals("b", hits.get(1).entry().documentId());
        assertEquals(.4, hits.get(1).similarity(), 1e-9);
    }

    @Test
    void rrfFeedsBothIndependentRanksIntoScoreAndExactClauseWins() {
        var engine =
                new KnowledgeEngine(
                        List.of(
                                entry("a", "第三条 定制商品不予退款"),
                                entry("b", "定制商品不适用普通条款，严禁违规退款"),
                                entry("c", "第三条 定 制 商 品 不 予 退 款")));
        var hits = engine.search("定制商品不予退款", true, 3);
        assertEquals("a", hits.get(0).entry().documentId());
        assertEquals(1, hits.get(0).score(), 1e-9);
        assertTrue(hits.get(0).exact());
        var both = hits.get(1);
        assertEquals("b", both.entry().documentId());
        assertEquals(2, both.lexicalRank());
        assertEquals(3, both.characterRank());
        assertEquals((61.0 / 62 + 61.0 / 63) / 2, both.score(), 1e-9);
    }

    @Test
    @EnabledIfSystemProperty(named = "studio.knowledge.benchmark", matches = "true")
    void syntheticMeasurements() {
        var docs = new ArrayList<Entry>();
        for (int i = 0; i < 2000; i++)
            docs.add(
                    entry(
                            Integer.toString(i),
                            "政策第"
                                    + i
                                    + "项 第三章 适用条款 编号 AB-"
                                    + i
                                    + " 返还货款须遵循约定。"
                                    + "退换货须提交申请。包装完好并提供发票号码。".repeat(9)));
        long begin = System.nanoTime();
        var engine = new KnowledgeEngine(docs);
        double buildMs = (System.nanoTime() - begin) / 1e6;
        for (boolean hybrid : new boolean[] {false, true}) {
            long[] nanos = new long[100];
            for (int i = -30; i < nanos.length; i++) {
                String query = i % 2 == 0 ? "退货申请发票" : "AB-" + (1000 + i);
                long start = System.nanoTime();
                var hits = engine.search(query, hybrid, 5);
                long elapsed = System.nanoTime() - start;
                assertFalse(hits.isEmpty());
                if (i >= 0) nanos[i] = elapsed;
            }
            Arrays.sort(nanos);
            System.out.printf(
                    Locale.ROOT,
                    "KnowledgeEngine: n=%d hybrid=%s index=%.2fms p50=%.2fms p95=%.2fms%n",
                    docs.size(),
                    hybrid,
                    buildMs,
                    nanos[49] / 1e6,
                    nanos[94] / 1e6);
        }
    }
}
