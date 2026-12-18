package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.applications.AgentApplicationsApiTest;
import io.agentstudio.platform.commons.concurrent.StudioExecutors;
import io.agentstudio.platform.config.PlatformConfiguration;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;
import io.agentstudio.platform.persistence.Jdbc;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.SQLException;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;

class DebugRunAssociationsTest {
    private final AgentApplicationsApiTest fixture = new AgentApplicationsApiTest();
    private final String session = UUID.randomUUID().toString();
    private final String run = UUID.randomUUID().toString();
    private String attempt = UUID.randomUUID().toString();
    private final ObjectNode link = JSON.createObjectNode().put("id", session);
    private final ArrayNode raw = JSON.createArrayNode();
    private final AtomicInteger connections = new AtomicInteger();
    private final CountDownLatch entered = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private Accounts.Actor actor;

    @BeforeEach void setup() throws Exception {
        fixture.setup();
        actor = fixture.actor;
        // The controlled pause must not block the unrelated attempt stripe.
        String scope = Passwords.digest("debug-locator/1:" + actor.tenantId() + "/"
                + actor.spaceId() + "/" + actor.userId());
        while (Math.floorMod((scope + ":run:" + run).hashCode(), 128)
                == Math.floorMod((scope + ":attempt:" + attempt).hashCode(), 128))
            attempt = UUID.randomUUID().toString();
        raw.addObject().put("type", "session.run_started").put("seq", 4)
                .put("id", UUID.randomUUID().toString())
                .putObject("payload").put("run_id", run).put("attempt_id", attempt);
    }

    private DebugRunAssociations delayed(int capacity, boolean failFirst) {
        var source = (DataSource) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {DataSource.class}, (proxy, method, args) -> {
                    if ("getConnection".equals(method.getName())) connections.incrementAndGet();
                    if ("getConnection".equals(method.getName()) && entered.getCount() > 0
                            && Thread.currentThread().getName().startsWith("studio-observability-")) {
                        entered.countDown();
                        if (!release.await(5, TimeUnit.SECONDS)) throw new SQLException("fixture timeout");
                        if (failFirst) throw new SQLException("synthetic outage");
                    }
                    try {
                        return method.invoke(fixture.db.source, args);
                    } catch (InvocationTargetException wrapped) {
                        throw wrapped.getCause();
                    }
                });
        return new DebugRunAssociations(new Jdbc(source), StudioExecutors.from(
                new PlatformConfiguration(Map.of("STUDIO_POOL_OBSERVABILITY_THREADS", "1",
                        "STUDIO_POOL_OBSERVABILITY_QUEUE", Integer.toString(capacity)))));
    }

    @Test void slowWriteDoesNotBlockPollsAndLookupPersistsOnlyItsOwnQueuedKey() throws Exception {
        try (var index = delayed(8, false)) {
            try {
                index.observe(actor, link, raw);
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                for (int i = 0; i < 20; i++) index.observe(actor, link, raw);
                assertEquals(1, connections.get());
                raw.removeAll();
                link.removeAll();
                var other = new Accounts.Actor(actor.userId(), "other", actor.tenantId(),
                        "admin", "admin", true, "", "", "", "");
                assertEquals("RUN_LOCATOR_NOT_CAPTURED", assertThrows(Failure.class,
                        () -> index.lookup(other, "run", run)).getMessage());
                assertEquals(run, index.lookup(actor, "attempt", attempt).get("runId").asText());
            } finally {
                release.countDown();
            }
        }
        // After shutdown, a new index reads from storage without relying on the old pending map.
        var fresh = new DebugRunAssociations(fixture.db);
        assertEquals(session, fresh.lookup(actor, "run", run).get("sessionId").asText());
        assertEquals(attempt, fresh.lookup(actor, "trace", OfficialRunExport.traceId(
                actor.principal(), session, run)).get("attemptId").asText());
        assertEquals(5, connections.get(), "three persisted locators plus two lookup reads");
    }

    @Test void conflictingFactsBeforeCommitRemainAmbiguousForAllLocators() throws Exception {
        try (var index = delayed(8, false)) {
            try {
                index.observe(actor, link, raw);
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                ((ObjectNode) raw.get(0)).put("id", UUID.randomUUID().toString());
                index.observe(actor, link, raw);
            } finally {
                release.countDown();
            }
            for (var key : Map.of("run", run, "attempt", attempt, "trace",
                    OfficialRunExport.traceId(actor.principal(), session, run)).entrySet())
                assertEquals("RUN_LOCATOR_AMBIGUOUS", assertThrows(Failure.class,
                        () -> index.lookup(actor, key.getKey(), key.getValue())).getMessage());
        }
    }

    @Test void saturationAndTransientFailureDoNotLoseAQueuedFact() throws Exception {
        // First write is paused, second queued, third must apply backpressure.
        try (var index = delayed(1, true)) {
            try {
                index.observe(actor, link, raw);
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                assertEquals(2, connections.get());
            } finally {
                release.countDown();
            }
            assertEquals(session, index.lookup(actor, "run", run).get("sessionId").asText());
        }
        var fresh = new DebugRunAssociations(fixture.db);
        assertEquals(run, fresh.lookup(actor, "attempt", attempt).get("runId").asText());
        assertEquals(run, fresh.lookup(actor, "trace", OfficialRunExport.traceId(
                actor.principal(), session, run)).get("runId").asText());
    }
}
