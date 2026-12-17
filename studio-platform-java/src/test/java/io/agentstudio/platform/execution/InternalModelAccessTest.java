package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;

import io.agentstudio.platform.compilation.DefinitionCompiler;
import io.agentstudio.platform.config.ServiceOrigins;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.fixtures.ProjectionFixture;
import io.agentstudio.platform.persistence.ConfigurationApiTest;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.resources.SessionFileAccess;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

class InternalModelAccessTest {
    private final String gateway = UUID.randomUUID().toString();
    private final String managed = UUID.randomUUID().toString();
    private final ServiceOrigins origins = new ServiceOrigins(Map.of());
    private final ServiceOrigins nativeOrigins = origins.nativeAgentScope(
            URI.create("http://localhost:18001"), URI.create("http://localhost:18002"),
            URI.create("http://localhost:18003"));
    private final HttpClient http = HttpClient.newHttpClient();

    @Test
    void nativeDataPlaneHasOnlyModelAndKnowledgeReads() throws Exception {
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL");
        try (var connection = source.getConnection()) {
            ProjectionFixture.install(connection);
            var owner = new WorkspacePrincipal("t", "w", "u");
            var resources = new Resources(new Jdbc(source), new byte[32], Set.of());
            var store = new ConfigurationStore(source);
            var models = JSON.createObjectNode();
            models.putArray("vaultIds");
            models.putArray("models").addObject().put("tenantId", "t").put("workspaceId", "w")
                    .put("userId", "u").put("id", "demo").put("revision", "1")
                    .putObject("configuration").put("modelName", "initial")
                    .put("credentialRef", "MODEL_KEY").put("baseUrl", "https://example.org/v1");
            var compiler = new DefinitionCompiler(models, resources);
            var definition = JSON.readTree(ConfigurationApiTest.DEFINITION);
            ((ObjectNode) definition.at("/members/0")).put("systemPrompt", "Explain")
                    .putObject("model").put("id", "demo").put("revision", "1");
            var saved = store.save(owner, null, null, "agent", definition);
            String id = compiler.compile(owner, saved).path("model").asText().substring(7);
            String path = "/internal/agent-models/" + id;
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            URI root = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            var links = new ExecutionLinks(source, store, compiler, new OfficialServiceClient(root, gateway));
            server.createContext("/", new InternalModelAccess(resources, gateway, origins, managed,
                    nativeOrigins).knowledge(links));
            server.start();
            try {
                assertEquals(200, call(root, "GET", path + "/pin", managed));
                assertEquals(200, call(root, "GET", path + "/pin", gateway));
                assertEquals(401, call(root, "GET", path + "/pin", UUID.randomUUID().toString()));
                assertEquals(400, call(root, "POST", path + "/knowledge", managed));
                assertEquals(401, call(root, "GET", path + "/pin?file=true", managed));
                assertEquals(401, call(root, "POST", path + "/pin", managed));
                assertEquals(401, call(root, "POST", SessionFileAccess.PATH, managed));
                assertEquals(401, call(root, "POST", "/internal/agent-skills/python", managed));
                assertEquals(404, call(root, "POST", SessionFileAccess.PATH, gateway));
            } finally {
                server.stop(0);
            }
        }
    }

    private int call(URI root, String method, String path, String token) throws Exception {
        var request = HttpRequest.newBuilder(root.resolve(path))
                .header("Authorization", "Bearer " + token)
                .method(method, method.equals("GET") ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString("{}"))
                .build();
        return http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
    }
}
