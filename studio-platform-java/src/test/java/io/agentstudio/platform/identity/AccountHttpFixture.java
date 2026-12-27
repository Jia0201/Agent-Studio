package io.agentstudio.platform.identity;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;

import io.agentstudio.platform.fixtures.ProjectionFixture;
import io.agentstudio.platform.http.PlatformServer;
import io.agentstudio.platform.http.WorkbenchFixture;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.persistence.PlatformSchema;
import io.agentstudio.platform.resources.Resources;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.*;

import java.net.*;
import java.net.http.*;
import java.util.*;

/** Existing workbench HTTP fixture shared by account and key endpoint tests. */
abstract class AccountHttpFixture {
    static final String PASSWORD = UUID.randomUUID() + "Ab9!";
    Jdbc db;
    Accounts accounts;
    Resources resources;
    PlatformServer server;
    Map<String, String> admin;
    HttpClient client;
    CookieManager cookies;

    @BeforeEach
    void start() throws Exception {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        db = new Jdbc(ds, PlatformSchema.CURRENT);
        db.read(
                c -> {
                    ProjectionFixture.install(c);
                    return null;
                });
        accounts = new Accounts(db, true);
        resources = new Resources(db, new byte[32], Set.of("http://127.0.0.1:18107/v1"));
        admin = accounts.bootstrap("19900000001", PASSWORD, "测试管理员");
        var accountApi =
                new WorkbenchFixture(accounts, resources, Set.of("http://127.0.0.1:5180"), false);
        var blobs = new java.util.concurrent.ConcurrentHashMap<String, byte[]>();
        accountApi.assets =
                new AccountAssets(
                        accounts,
                        new AccountAssets.Blobs() {
                            public void put(String k, byte[] v) {
                                blobs.put(k, v);
                            }

                            public byte[] get(String k) {
                                return blobs.get(k);
                            }
                        });
        server =
                new PlatformServer(
                        0,
                        new ConfigurationStore(ds, db.schema),
                        Map.of(),
                        null,
                        accountApi.build());
        server.start();
        resetClient();
        login("19900000001", PASSWORD);
    }

    @AfterEach
    void stop() {
        if (server != null) server.close();
    }

    void resetClient() {
        cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        client = HttpClient.newBuilder().cookieHandler(cookies).build();
    }

    HttpResponse<String> call(String method, String path, Object body) throws Exception {
        return call(method, path, body, true, null);
    }

    HttpResponse<String> call(String method, String path, Object body, boolean csrf, String key)
            throws Exception {
        var b =
                HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + server.port() + "/api" + path));
        if (csrf) b.header("Origin", "http://127.0.0.1:5180").header("X-Studio-Request", "1");
        if (key != null) b.header("Idempotency-Key", key);
        if (body != null) b.header("Content-Type", "application/json");
        b.method(
                method,
                body == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(Jdbc.json(body)));
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    JsonNode json(HttpResponse<String> r) {
        try {
            return ConfigurationStore.JSON.readTree(r.body());
        } catch (Exception e) {
            throw new AssertionError(r.body());
        }
    }

    JsonNode ok(HttpResponse<String> r) {
        assertTrue(r.statusCode() >= 200 && r.statusCode() < 300, r.statusCode() + " " + r.body());
        return json(r);
    }

    void login(String phone, String password) throws Exception {
        var captcha = ok(call("GET", "/auth/captcha", null));
        ok(
                call(
                        "POST",
                        "/auth/login/password",
                        Map.of(
                                "phone",
                                phone,
                                "password",
                                password,
                                "challengeId",
                                captcha.path("challengeId").asText(),
                                "captcha",
                                "T3ST")));
    }

    String session() {
        return cookies.getCookieStore().getCookies().stream()
                .filter(c -> c.getName().equals("studio_session"))
                .findFirst()
                .orElseThrow()
                .getValue();
    }
}
