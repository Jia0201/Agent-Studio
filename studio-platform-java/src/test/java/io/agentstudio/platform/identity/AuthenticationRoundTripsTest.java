package io.agentstudio.platform.identity;

import static io.agentstudio.platform.persistence.Jdbc.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;

import io.agentstudio.platform.commons.logging.JdbcTiming;
import io.agentstudio.platform.fixtures.ProjectionFixture;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;
import io.agentstudio.platform.persistence.Jdbc;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.util.Map;
import java.util.UUID;

class AuthenticationRoundTripsTest {
    private static final String PHONE = "19900000841";
    private static final String PASSWORD = Passwords.token();
    private Connection keeper;
    private Accounts accounts;

    @BeforeEach
    void setup() throws Exception {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL");
        keeper = ds.getConnection();
        ProjectionFixture.install(keeper);
        accounts = new Accounts(new Jdbc(ds), true);
        accounts.bootstrap(PHONE, PASSWORD, "Controlled");
    }

    @AfterEach
    void close() throws Exception {
        keeper.close();
    }

    private JsonNode input(Accounts.Challenge challenge, String answer) {
        return node(Map.of("phone", PHONE, "password", PASSWORD,
                "challengeId", challenge.id(), "captcha", answer));
    }

    @Test
    void captchaAndLoginReuseConnectionsWithoutHoldingOneForPasswordHashing() throws Exception {
        Accounts.Challenge challenge;
        try (var metrics = JdbcTiming.begin()) {
            challenge = accounts.captcha(null, null, "controlled");
            assertEquals(1, metrics.borrows());
            assertTrue(metrics.statements() <= 4);
        }
        var body = input(challenge, "T3ST");
        Accounts.Login login;
        try (var metrics = JdbcTiming.begin()) {
            login = accounts.login(body, challenge.id(), challenge.browser(), null, "controlled");
            assertEquals(2, metrics.borrows());
        }
        assertNotNull(accounts.authenticate(login.token()));
        assertEquals(400, assertThrows(Failure.class, () -> accounts.login(
                body, challenge.id(), challenge.browser(), null, "controlled")).status);
        var next = accounts.captcha(null, challenge.browser(), "controlled");
        var replacement = accounts.login(input(next, "T3ST"), next.id(), next.browser(), login.token(), "controlled");
        assertNotNull(accounts.authenticate(replacement.token()));
        assertNull(accounts.authenticate(login.token()));
    }

    @Test
    void invalidAnswerConsumesChallengeAndCommitsLimitAndAudit() throws Exception {
        var challenge = accounts.captcha(null, null, "controlled");
        try (var metrics = JdbcTiming.begin()) {
            var failure = assertThrows(Failure.class, () -> accounts.login(
                    input(challenge, "NO"), challenge.id(), challenge.browser(), null, "controlled"));
            assertEquals("CAPTCHA_INVALID", failure.getMessage());
            assertEquals(1, metrics.borrows());
        }
        assertTrue(consumed(challenge));
        assertEquals(1, hits("login-ip:controlled"));
        assertEquals(1, hits("login-phone:+86" + PHONE));
        assertNotNull(one(keeper, "SELECT id FROM studio_auth_login_log WHERE result_code='invalid_captcha'"));
    }

    @Test
    void ipRejectionLeavesPhoneAndChallengeUntouched() throws Exception {
        var challenge = accounts.captcha(null, null, "controlled");
        update(keeper, "INSERT INTO studio_auth_rate (auth_rate_id,rate_bucket,hits) VALUES (?,?,?)",
                Passwords.digest("login-ip:controlled"), System.currentTimeMillis() / 60000 + 1, 20);
        assertEquals(429, assertThrows(Failure.class, () -> accounts.login(
                input(challenge, "T3ST"), challenge.id(), challenge.browser(), null, "controlled")).status);
        assertFalse(consumed(challenge));
        assertEquals(0, hits("login-phone:+86" + PHONE));
        assertNotNull(one(keeper, "SELECT id FROM studio_auth_login_log WHERE result_code='rate_limited'"));
    }

    @Test
    void cleanupOnlyOnDemandWithBoundedBatchesAndNoBlockingRetry() throws Exception {
        for (int i = 0; i < 130; i++) {
            update(keeper, "INSERT INTO studio_auth_challenge"
                    + " (challenge_id,answer_hash,binding_hash,expires_at) VALUES (?,?,?,?)",
                    "expired-" + i, "test", "peer", 1000);
        }
        var current = accounts.captcha(null, null, "controlled");
        var queued = new java.util.ArrayDeque<Runnable>();
        var cleanup = new ChallengeCleanup(accounts.db, queued::add, 0);
        cleanup.onIssued(59_999);
        assertTrue(queued.isEmpty());
        cleanup.onIssued(60_000);
        cleanup.onIssued(60_001);
        assertEquals(1, queued.size());
        queued.remove().run();
        assertEquals(3, number(one(keeper, "SELECT COUNT(*) AS n FROM studio_auth_challenge"), "n"));
        cleanup.onIssued(120_000);
        queued.remove().run();
        assertEquals(1, number(one(keeper, "SELECT COUNT(*) AS n FROM studio_auth_challenge"), "n"));
        assertFalse(consumed(current));
        var busy = new ChallengeCleanup(accounts.db, task -> {
            throw new java.util.concurrent.RejectedExecutionException();
        }, 0);
        assertDoesNotThrow(() -> busy.onIssued(60_000));
    }

    private boolean consumed(Accounts.Challenge challenge) throws Exception {
        return yes(one(keeper, "SELECT is_consumed FROM studio_auth_challenge WHERE challenge_id=?",
                challenge.id()), "is_consumed");
    }

    private long hits(String key) throws Exception {
        var row = one(keeper, "SELECT hits FROM studio_auth_rate WHERE auth_rate_id=?", Passwords.digest(key));
        return row == null ? 0 : number(row, "hits");
    }
}
