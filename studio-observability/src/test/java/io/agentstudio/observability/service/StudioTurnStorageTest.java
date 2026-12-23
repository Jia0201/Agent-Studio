package io.agentstudio.observability.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import io.agentstudio.observability.config.ObservabilityProperties;
import io.agentstudio.observability.model.ObsDomainModels.SpanData;
import io.agentstudio.observability.persistence.DetailSharding;
import io.agentstudio.observability.persistence.IsolatedObservationDatabase;
import io.agentstudio.observability.persistence.ObsEntities.ObsDetailRow;
import io.agentstudio.observability.persistence.ObsEntities.ObsTraceRow;
import io.agentstudio.observability.persistence.ObsMappers.ObsDetailMapper;
import io.agentstudio.observability.persistence.ObsMappers.ObsTraceMapper;
import io.agentstudio.observability.persistence.ObservabilityOrmConfig.ObsOrm;
import io.agentstudio.observability.security.RequestScope;
import io.agentstudio.observability.security.ScopeSecurityFilter;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(properties = {"studio.obs.env=test", "studio.obs.capture-content=false"})
class StudioTurnStorageTest extends IsolatedObservationDatabase {
    @Autowired private ObservabilityIngestService ingest;
    @Autowired private ObservabilityQueryService query;
    @Autowired private ObservabilityProperties properties;
    @Autowired private AlertService alerts;
    @Autowired private ObsOrm orm;

    private final String tenant = "tenant";
    private final String space = UUID.randomUUID().toString();
    private final String session = UUID.randomUUID().toString();

    @DynamicPropertySource
    static void turnSettings(DynamicPropertyRegistry config) {
        String secret = UUID.randomUUID().toString();
        config.add("studio.obs.turn-secret", () -> secret);
    }

    @AfterEach
    void clear() {
        RequestScope.clear();
    }

    private void write(SpanData span) {
        RequestScope.bind(new RequestScope(tenant, space, "collector", Set.of("ingest"), false));
        ingest.ingest(List.of(span), List.of(), List.of(), List.of());
    }

    private void member(String tenantId, String workspaceId) {
        RequestScope.bind(new RequestScope(tenantId, workspaceId, "member", Set.of("read", "read-turns"), true));
    }

    private Map<String, Object> search(String text, int limit, int offset) {
        return query.listTraces(text, null, null, null, null, null, limit, offset);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> rows(Map<String, Object> result, String key) {
        return (List<Map<String, Object>>) result.get(key);
    }

    private SpanData root(int round) {
        var span = new SpanData();
        span.sessionId = session;
        span.runId = "00000000-0000-0000-0000-%012d".formatted(round);
        String id = ScopeSecurityFilter.sha256Hex(String.join("\n", "studio:observed:v1", tenant, space, session, span.runId));
        span.traceId = id.substring(0, 32);
        span.spanId = id.substring(32, 48);
        span.serviceName = "studio-agent-java";
        span.agentId = "test-agent";
        span.name = span.operationName = "invoke_agent";
        span.kind = "agent";
        span.startTimeMs = round * 100L;
        span.endTimeMs = span.startTimeMs + 30;
        span.durationMs = 30;
        span.attributes.put("studio.observation_source", "gateway_run_window");
        span.attributes.put("studio.engine", "agentscope-service-java-2.0.5");
        span.attributes.put("studio.usage_captured", false);
        span.attributes.put("studio.run_status", "succeeded");
        span.attributes.put("studio.configuration_revision", "1");
        span.attributes.put("studio.start_sequence", 1L);
        span.attributes.put("studio.end_sequence", 4L);
        span.turnQuery = "问题-Case-" + round;
        span.turnReply = "最终答复-" + round;
        return span;
    }

    @Test
    void searchesOnlyVisibleTurnsBeforeCountingAndPaging() {
        SpanData first = root(1);
        write(first);
        write(root(2));
        write(root(3));
        member(tenant, space);
        assertEquals(3, search(session, 1, 0).get("total"));
        var page = search("问题-case-", 1, 1);
        assertEquals(3, page.get("total"));
        assertEquals(1, rows(page, "items").size());
        assertEquals("问题-Case-2", rows(page, "items").get(0).get("input_preview"));
        assertEquals(first.traceId, rows(search("最终答复-1", 1, 0), "items").get(0).get("trace_id"));
        var detail = query.getTraceDetail(first.traceId);
        assertEquals(first.turnQuery, ((Map<?, ?>) detail.get("trace")).get("input_preview"));
        assertEquals(first.turnReply, rows(detail, "spans").get(0).get("output_preview"));
        assertEquals(detail, query.findTraceByRunId(first.runId));
        assertTrue(rows(query.listSignalsForTrace(first.traceId, 0, 20), "items").isEmpty());

        for (var identity : List.of(
                new RequestScope(tenant, space, "member", Set.of("read"), true),
                new RequestScope(tenant, space, "external", Set.of("read"), false),
                new RequestScope(tenant, space, "admin", Set.of("admin", "read", "read-turns"), false))) {
            RequestScope.bind(identity);
            assertEquals(0, search("问题", 1, 0).get("total"));
            assertEquals(0, search("最终答复", 1, 0).get("total"));
            assertEquals(3, search(session, 3, 0).get("total"));
            assertFalse(search(session, 3, 0).toString().contains("问题"));
            assertFalse(query.getTraceDetail(first.traceId).toString().contains("问题"));
            assertFalse(query.findTraceByRunId(first.runId).toString().contains("最终答复"));
        }
        member(tenant, "another");
        assertNull(query.getTraceDetail(first.traceId));
        assertEquals(0, search("问题", 3, 0).get("total"));
        member("another", space);
        assertNull(query.findTraceByRunId(first.runId));
        assertEquals(0, search("最终答复", 3, 0).get("total"));
    }

    @Test
    void searchesBeyondListExcerptButNeverBeyondCurrentRedactionLimits() {
        SpanData turn = root(1);
        turn.turnQuery = "问".repeat(600) + "尾部匹配";
        turn.turnReply = "联系 test-turn@example.invalid 确认";
        write(turn);
        assertFalse(turn.turnReply.contains("example.invalid"));
        member(tenant, space);
        assertEquals(0, search("example.invalid", 10, 0).get("total"));
        var page = search("尾部匹配", 10, 0);
        assertEquals(1, page.get("total"));
        var preview = (String) rows(page, "items").get(0).get("input_preview");
        assertEquals(512, preview.length());
        assertTrue(preview.endsWith("…"));
        assertEquals(preview, rows(search("", 10, 0), "items").get(0).get("input_preview"));
        assertEquals(turn.turnQuery, rows(query.getTraceDetail(turn.traceId), "spans").get(0).get("input_preview"));
        int previous = properties.getMaxPayloadChars();
        try {
            properties.setMaxPayloadChars(80);
            assertEquals(0, search("尾部匹配", 10, 0).get("total"));
            assertFalse(query.getTraceDetail(turn.traceId).toString().contains("尾部匹配"));
        } finally {
            properties.setMaxPayloadChars(previous);
        }
    }

    @Test
    void storesOneOwnerBoundRowOutsideOrdinaryContentAndHidesItWhenDisabled() {
        SpanData root = root(1);
        write(root);
        write(root(1));
        orm.runSession(sql -> {
            var trace = sql.getMapper(ObsTraceMapper.class).selectOne(new LambdaQueryWrapper<ObsTraceRow>()
                    .eq(ObsTraceRow::getTenantId, tenant).eq(ObsTraceRow::getWorkspaceId, space)
                    .eq(ObsTraceRow::getTraceId, root.traceId));
            assertNull(trace.getInputPreview());
            assertNull(trace.getOutputPreview());
            DetailSharding.runWithShard(DetailSharding.tableForTrace(tenant, space, root.traceId), () -> {
                var rows = sql.getMapper(ObsDetailMapper.class).selectList(new LambdaQueryWrapper<ObsDetailRow>()
                        .eq(ObsDetailRow::getTenantId, tenant).eq(ObsDetailRow::getWorkspaceId, space)
                        .eq(ObsDetailRow::getTraceId, root.traceId));
                var io = rows.stream().filter(r -> "studio_io".equals(r.getRowKind())).toList();
                assertEquals(1, io.size());
                assertEquals(root.turnQuery, io.get(0).getInputPreview());
                assertEquals(root.turnReply, io.get(0).getOutputPreview());
                var span = rows.stream().filter(r -> "span".equals(r.getRowKind())).findFirst().orElseThrow();
                assertEquals(span.getId(), io.get(0).getOwnerId());
                assertNull(span.getInputPreview());
                assertNull(span.getOutputPreview());
            });
        });
        member(tenant, space);
        String secret = properties.getTurnSecret();
        try {
            properties.setCaptureContent(true);
            properties.setTurnSecret("");
            assertEquals(0, search("问题", 10, 0).get("total"));
            assertFalse(query.getTraceDetail(root.traceId).toString().contains("最终答复"));
            assertThrows(IllegalArgumentException.class, () -> write(root(2)));
        } finally {
            properties.setTurnSecret(secret);
            properties.setCaptureContent(false);
        }
        member(tenant, space);
        assertEquals(1, search("问题", 10, 0).get("total"));
    }

    @Test
    void allowsLinkedChildrenButRejectsRootReplacementAndUnrelatedSpans() {
        var root = root(1);
        write(root);
        var ordinary = root(1);
        ordinary.turnQuery = ordinary.turnReply = null;
        ordinary.endTimeMs++;
        assertThrows(IllegalArgumentException.class, () -> write(ordinary));
        ordinary.spanId = "unrelated";
        assertThrows(IllegalArgumentException.class, () -> write(ordinary));
        ordinary.parentSpanId = "unknown";
        assertThrows(IllegalArgumentException.class, () -> write(ordinary));
        ordinary.parentSpanId = root.spanId;
        ordinary.sessionId = "other-session";
        assertThrows(IllegalArgumentException.class, () -> write(ordinary));
        ordinary.sessionId = session;
        ordinary.agentId = "child-agent";
        ordinary.startTimeMs = root.startTimeMs - 1;
        ordinary.inputPreview = "ordinary-input";
        write(ordinary);
        member(tenant, space);
        var detail = query.getTraceDetail(root.traceId);
        assertEquals(root.agentId, ((Map<?, ?>) detail.get("trace")).get("agent_id"));
        assertEquals(2, rows(detail, "spans").size());
        for (var span : rows(detail, "spans")) {
            boolean isRoot = root.spanId.equals(span.get("span_id"));
            assertEquals(isRoot ? root.turnQuery : null, span.get("input_preview"));
            assertEquals(isRoot ? root.turnReply : null, span.get("output_preview"));
        }
        assertEquals(0, search("ordinary-input", 10, 0).get("total"));
    }

    @Test
    void alertsAndNotificationHistoryContainNoTurnText() {
        var admin = new RequestScope(tenant, space, "admin", Set.of("admin"), false);
        RequestScope.bind(admin);
        alerts.saveRule("high_latency", 0, true, "warning");
        SpanData slow = root(1);
        slow.endTimeMs = slow.startTimeMs + 60_000;
        slow.durationMs = 60_000;
        write(slow);
        RequestScope.bind(admin);
        var results = alerts.listAlerts(10, null, null, null);
        assertFalse(rows(results, "items").isEmpty());
        for (var result : List.of(results, alerts.listNotifications(10, null, null),
                alerts.listHistory(10, null, null, null))) {
            assertFalse(result.toString().contains(slow.turnQuery));
            assertFalse(result.toString().contains(slow.turnReply));
        }
    }
}
