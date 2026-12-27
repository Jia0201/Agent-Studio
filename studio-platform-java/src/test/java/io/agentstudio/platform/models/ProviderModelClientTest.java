package io.agentstudio.platform.models;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;

import io.agentstudio.contracts.model.ModelGateway;
import io.agentstudio.contracts.model.ModelGatewayFactory;
import io.agentstudio.modelgateway.http.LoopbackFixture;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;
import io.agentstudio.platform.resources.Resources;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.InetSocketAddress;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;

class ProviderModelClientTest {
    private final String secret = UUID.randomUUID().toString();
    private final AtomicInteger calls = new AtomicInteger();
    private final AtomicBoolean correctRequest = new AtomicBoolean(true);
    private HttpServer server;
    private String url;
    private Resources resources;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        url = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/models";
        resources = new Resources(null, new byte[32], Set.of(url));
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private void serve(String provider, String secondQuery, int status, IntFunction<String> pages) {
        server.createContext("/", exchange -> {
            try (exchange) {
                int page = calls.incrementAndGet();
                var headers = exchange.getRequestHeaders();
                boolean anthropic = provider.equals("anthropic");
                boolean google = provider.equals("google");
                if (!exchange.getRequestMethod().equals("GET")
                        || !"no-cache".equals(headers.getFirst("Cache-Control"))
                        || !exchange.getRequestURI().getPath().equals("/v1/models")
                        || !Objects.equals(exchange.getRequestURI().getRawQuery(),
                                page == 1 ? null : secondQuery)
                        || !Objects.equals(headers.getFirst("x-goog-api-key"), google ? secret : null)
                        || !Objects.equals(headers.getFirst("x-api-key"), anthropic ? secret : null)
                        || !Objects.equals(headers.getFirst("anthropic-version"),
                                anthropic ? "2023-06-01" : null)
                        || !Objects.equals(headers.getFirst("Authorization"),
                                anthropic || google ? null : "Bearer " + secret))
                    correctRequest.set(false);
                if (status == 302) exchange.getResponseHeaders().set("Location", url + "/other");
                if (status == 503) exchange.getResponseHeaders().set("Retry-After", "0");
                byte[] body = pages.apply(page).getBytes(UTF_8);
                exchange.sendResponseHeaders(status, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
    }

    @ParameterizedTest
    @CsvSource({"openai,after", "anthropic,after_id"})
    void listsFreshPagesDeduplicatesAndUsesProviderAuth(String provider, String cursor) {
        serve(provider, cursor + "=a", 200, page -> switch (page) {
            case 1 -> """
                    {"data":[{"id":"a"}],"has_more":true,"last_id":"a"}
                    """;
            case 2 -> """
                    {"data":[{"id":"a"},{"id":"team/b:v1.2+3@now"}],"has_more":false}
                    """;
            default -> "{\"data\":[{\"id\":\"new\"}]}";
        });
        var first = ProviderModelClient.list(resources, provider, url, secret);
        assertEquals(List.of("team/b:v1.2+3@now", "a"), first.ids());
        assertEquals(2, first.requests());
        assertTrue(correctRequest.get());
        var second = ProviderModelClient.list(resources, provider, url, secret);
        assertTrue(second.ids().equals(List.of("new")));
        assertEquals(1, second.requests());
        assertEquals(3, calls.get());
    }

    @Test
    void sortsAllPagesByCreationTimeAndKeepsNewestOccurrenceOfEachId() {
        serve("openai", "after=earlier", 200, page -> page == 1 ? """
                {"data":[
                  {"id":"undated"},
                  {"id":"later","created":1735689600},
                  {"id":"milliseconds","created":1735776000000},
                  {"id":"earlier","created_at":"2025-01-04T00:00:00Z"}],
                 "has_more":true,"last_id":"earlier"}
                """ : """
                {"data":[
                  {"id":"earlier","created":1735689600},
                  {"id":"seconds","created":1735862400},
                  {"id":"later","created_at":"2025-01-05T00:00:00Z"},
                  {"id":"oldest","created_at":"2025-01-01T00:00:00Z"}],
                 "has_more":false}
                """);
        var result = ProviderModelClient.list(resources, "openai", url, secret);
        assertEquals(List.of("later", "earlier", "seconds", "milliseconds", "oldest", "undated"),
                result.ids());
        assertEquals(2, result.requests());
        assertTrue(correctRequest.get());
    }

    @Test
    void missingTimestampsFallBackToDatedIdsThenNumericVersionsWithStableTies() {
        serve("openai", null, 200, page -> """
                {"data":[
                  {"id":"alias-a"},
                  {"id":"gpt-4.1-2025-04-14"},
                  {"id":"gpt-6.2-sol","created":0},
                  {"id":"gpt-6.10-preview","created_at":"unknown"},
                  {"id":"gpt-5.4-nano-2026-03-17"},
                  {"id":"qwen3.5-72b"},
                  {"id":"alias-b"},
                  {"id":"model-20251221"},
                  {"id":"gpt-6.2-fast"},
                  {"id":"deepseek-v4-flash"}]}
                """);
        var result = ProviderModelClient.list(resources, "openai", url, secret);
        assertEquals(List.of("gpt-5.4-nano-2026-03-17", "model-20251221", "gpt-4.1-2025-04-14",
                "gpt-6.10-preview", "gpt-6.2-sol", "gpt-6.2-fast", "deepseek-v4-flash",
                "qwen3.5-72b", "alias-a", "alias-b"), result.ids());
    }

    @Test
    void limitsUseOnlyBoundedNumericInputOrContextFieldsForEachExactModel() {
        serve("openai", null, 200, page -> """
                {"data":[
                  {"id":"base","context_length":131072,"max_input_tokens":110000,"max_tokens":8192},
                  {"id":"base-v2","context_window":16384},
                  {"id":"base-v2","contextWindow":8192},
                  {"id":"unknown","context_length":"128k","max_tokens":65536,"max_output_tokens":16384},
                  {"id":"bad","context_length":0,"contextWindow":-1,"max_model_len":2147483648},
                  {"id":"disabled","available":false,"max_model_len":12345}]}
                """);
        assertEquals(Map.of("base", 110000, "base-v2", 8192),
                ProviderModelClient.list(resources, "openai", url, secret).contextWindows());
    }

    @Test
    void googleIncludesNonGenerativeModelsAcrossPages() {
        serve("google", "pageToken=b%26c%3D", 200, page -> page == 1 ? """
                {"models":[
                  {"name":"models/first","inputTokenLimit":1048576,"outputTokenLimit":8192,"supportedGenerationMethods":["generateContent"]},
                  {"name":"models/vector","supportedGenerationMethods":["embedContent"]}],
                 "nextPageToken":"b&c="}
                """ : """
                {"models":[{"name":"models/second"},{"name":"models/third",
                  "supportedGenerationMethods":[]}]}
                """);
        var result = ProviderModelClient.list(resources, "google", url, secret);
        assertEquals(List.of("first", "vector", "second", "third"), result.ids());
        assertEquals(Map.of("first", 1048576), result.contextWindows());
        assertEquals(2, result.requests());
        assertTrue(correctRequest.get());
    }

    @Test
    void excludesOnlyExplicitlyUnavailableModels() {
        serve("qwen", null, 200, page -> """
                {"data":[{"id":"unknown"},{"id":"deprecated","status":"deprecated"},
                {"id":"gone","status":"RETIRED"},{"id":"locked","available":false}]}
                """);
        assertEquals(List.of("unknown", "deprecated"), ProviderModelClient.list(resources, "qwen", url, secret).ids());
    }

    @Test
    void rejectsUnsafeIdsAndEchoedSecrets() {
        String encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(secret.getBytes(UTF_8));
        String hex = HexFormat.of().withUpperCase().formatHex(secret.getBytes(UTF_8));
        serve("deepseek", null, 200, page -> """
                {"data":[{"id":"a-%s"},{"id":"%s"},{"id":"%s"},{"id":"%s"},{"id":"bad query?"},
                         {"id":"-bad"},{"id":"%s"},{"id":"%s"},{"id":4},{"id":"ok"}]}
                """.formatted(secret, encoded, hex, "x".repeat(161), "y".repeat(160), secret));
        var result = ProviderModelClient.list(resources, "deepseek", url, secret);
        assertTrue(result.ids().equals(List.of("y".repeat(160), "ok")));
        assertTrue(correctRequest.get());
    }

    @ParameterizedTest
    @CsvSource({"401,422,AUTH_FAILED", "403,422,AUTH_FAILED", "404,422,UNSUPPORTED",
            "405,422,UNSUPPORTED", "429,429,RATE_LIMITED", "302,502,UNAVAILABLE",
            "503,502,UNAVAILABLE", "500,502,UNAVAILABLE"})
    void failuresAreSanitizedWithoutRedirectOrRetry(int upstream, int status, String code) {
        serve("openai", null, upstream, page -> secret);
        assertFailure(status, code);
        assertEquals(1, calls.get());
    }

    @Test
    void rejectsMissingArrayMalformedResponseOversizeAndUnsafeCursor() {
        serve("openai", null, 200, page -> switch (page) {
            case 1 -> "{}";
            case 2 -> secret;
            case 3 -> "{\"data\":[],\"has_more\":true}";
            case 4 -> "{\"data\":[],\"has_more\":true,\"last_id\":\"" + secret + "\"}";
            default -> "{\"data\":[]}" + " ".repeat(2 * 1024 * 1024);
        });
        for (int i = 1; i <= 5; i++) {
            assertFailure(502, "INVALID");
            assertEquals(i, calls.get());
        }
    }

    @Test
    void repeatingPageCannotReturnPartialList() {
        serve("openai", "after=a", 200,
                page -> "{\"data\":[{\"id\":\"a\"}],\"has_more\":true,\"last_id\":\"a\"}");
        assertFailure(502, "INVALID");
        assertEquals(2, calls.get());
        assertTrue(correctRequest.get());
    }

    @Test
    void checksCredentialAndOutboundOriginBeforeConnecting() throws Exception {
        serve("openai", null, 200, page -> "{\"data\":[]}");
        assertThrows(Failure.class,
                () -> ProviderModelClient.list(resources, "openai", url, secret + "\r\n"));
        assertThrows(Failure.class,
                () -> ProviderModelClient.list(resources, "openai", url + "/other", secret));
        var blocked = new Resources(null, new byte[32], Set.of(url), Set.of("https://models.example"));
        assertThrows(Failure.class,
                () -> ProviderModelClient.list(blocked, "openai", url, secret));
        assertEquals(0, calls.get());
        assertTrue(ProviderModelClient.list(resources, "openai", url, secret).ids().isEmpty());
    }

    @Test
    void modelManagementDirectoryHonorsTheSameGatewayPolicyAsCredentialProbes() throws Exception {
        var limited = new AtomicInteger();
        var traffic = ModelGatewayFactory.installed().create(new ModelGateway.Store() {
            public ModelGateway.Policy load() { return new ModelGateway.Policy(0, 1, 4, 5); }
            public ModelGateway.Totals totals() { return new ModelGateway.Totals(0, 0, 0, 0, 0); }
            public void add(ModelGateway.Totals delta) { limited.addAndGet((int) delta.limited()); }
        });
        serve("openai", null, 200, page -> "{\"data\":[]}");
        try (var binding = LoopbackFixture.bind(traffic, url)) {
            assertTrue(ProviderModelClient.list(resources, "openai", url, secret).ids().isEmpty());
            assertFailure(429, "RATE_LIMITED");
            assertEquals(1, calls.get());
            assertEquals(1, limited.get());
            traffic.settings(LoopbackFixture.change(new ModelGateway.Policy(1, 0, 4, 5)));
            assertTrue(ProviderModelClient.list(resources, "openai", url, secret).ids().isEmpty());
            assertEquals(2, calls.get());
            assertTrue(correctRequest.get());
        }
    }

    private void assertFailure(int status, String code) {
        var failure = assertThrows(Failure.class,
                () -> ProviderModelClient.list(resources, "openai", url, secret));
        assertEquals(status, failure.status);
        assertTrue(("MODEL_DIRECTORY_" + code).equals(failure.getMessage()));
        assertNull(failure.getCause());
    }
}
