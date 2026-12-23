package io.agentstudio.platform.identity;

import static io.agentstudio.platform.persistence.Jdbc.node;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.applications.AgentApplicationsApi;
import io.agentstudio.platform.applications.AgentPublicationsTest;
import io.agentstudio.platform.applications.PublicationApi;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.fixtures.ProjectionFixture;
import io.agentstudio.platform.http.*;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.resources.Resources;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.*;

import java.util.*;

/** Exercise the real session, HTTP route and relational queries without a runtime connection. */
class AgentApplicationDirectoryTest {
    private static final String PATH = "/agent-applications?";
    private static final ContractValidator PAGE = new ContractValidator("agent-directory.v1.schema.json");
    private final AccountsApiTest http = new AccountsApiTest();
    private ConfigurationStore store;
    private Accounts.Actor owner;
    private PublicationApi publication;

    @BeforeEach
    void setUp() throws Exception {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        var db = new Jdbc(ds);
        db.read(c -> {
            ProjectionFixture.install(c);
            return null;
        });
        var accounts = new Accounts(db, true);
        accounts.bootstrap("19900000315", AccountsApiTest.PASSWORD, "操场测试");
        var resources = new Resources(db, new byte[32], Set.of());
        store = new ConfigurationStore(ds);
        publication = new PublicationApi(store, resources, (p, s) -> AgentPublicationsTest.receipt(s));
        var apps = new AgentApplicationsApi(store, resources, null);
        var routes = new WorkbenchApi(
                new AccountApi(accounts, Set.of("http://127.0.0.1:5180"), false, null, false, Runnable::run),
                new DirectoryRoutes(resources, apps, publication, null, null, null, null, null, null),
                new ResourceRoutes(accounts, resources),
                new ConsumerRoutes(null, null, null, null), List.of(), null, null);
        http.server = new PlatformServer(0, store, Map.of(), null, routes);
        http.server.start();
        http.resetClient();
        http.login("19900000315", AccountsApiTest.PASSWORD);
        owner = accounts.authenticate(http.session());
    }

    @AfterEach
    void close() {
        http.stop();
    }

    private JsonNode definition(String name, String goal) throws Exception {
        var value = (ObjectNode) AgentPublicationsTest.definition(name);
        var p = value.putObject("presentation").put("versionId", UUID.randomUUID().toString())
                .put("kind", "single").put("templateKey", "single").put("goal", goal);
        p.putObject("members");
        p.putObject("icon").put("kind", "builtin").put("name", "bot");
        return value;
    }

    private String create(String name, String goal) throws Exception {
        return store.save(owner.principal(), null, null, UUID.randomUUID().toString(),
                definition(name, goal)).path("id").asText();
    }

    private JsonNode get(String query) throws Exception {
        return http.ok(http.call("GET", PATH + query, null));
    }

    private JsonNode page(String query) throws Exception {
        var result = get(query);
        assertTrue(PAGE.valid(result), result::toString);
        return result;
    }

    @Test
    void stablePagesAndLegacyCursorUseTheSameScope() throws Exception {
        for (var other : List.of(
                new WorkspacePrincipal("other", owner.spaceId(), owner.userId()),
                new WorkspacePrincipal(owner.tenantId(), "other", owner.userId()),
                new WorkspacePrincipal(owner.tenantId(), owner.spaceId(), "other"))) {
            store.save(other, null, null, "private-app", definition("Same", "Private"));
        }
        assertEquals(0, page("page=1").path("total").asInt());
        assertEquals(0, page("page=2&search=private").path("total").asInt());
        var expected = new TreeSet<String>();
        for (int i = 0; i < 13; i++) expected.add(create("Same", "Goal " + i));
        var legacy = get("limit=12");
        assertFalse(legacy.has("total"));
        assertTrue(legacy.path("nextCursor").isTextual());
        var first = page("page=1&pageSize=12&sort=updated");
        assertEquals(13, first.path("total").asInt());
        assertEquals(12, first.path("items").size());
        assertEquals(legacy.path("items"), first.path("items"));
        assertEquals(get("cursor=" + legacy.path("nextCursor").asText()).path("items"),
                page("page=2").path("items"));
        var actual = new ArrayList<String>();
        for (int n = 1; n <= 2; n++) {
            var result = page("sort=name&page=" + n);
            for (var item : result.path("items")) actual.add(item.path("id").asText());
        }
        assertEquals(new ArrayList<>(expected), actual);
        var overflow = page("page=100000&pageSize=100");
        assertEquals(13, overflow.path("total").asInt());
        assertTrue(overflow.path("items").isEmpty());
        assertEquals(0, page("page=1&source=external").path("total").asInt());
        assertEquals(0, page("page=1&source=imported").path("total").asInt());
        assertEquals(0, page("page=1&status=archived").path("total").asInt());
        assertEquals(first, page("page=1&source=native&status=all"));
    }

    @Test
    void filtersSearchAndCurrentDraftStatusBeforePaging() throws Exception {
        var id = create("abc", "Literal 100%_!");
        create("Zed", "Literal 100XYZ!");
        create("ABC Co", "Other");
        var sorted = page("pageSize=1&sort=name&search=ABC");
        assertEquals(2, sorted.path("total").asInt());
        assertEquals(id, sorted.at("/items/0/id").asText());
        assertEquals(2, page("pageSize=1&search=LiTeRaL").path("total").asInt());
        assertEquals(1, page("page=1&search=%25_%21").path("total").asInt());
        publication.publications.publish(owner, id,
                node(Map.of("expectedRevision", 1, "expectedDeploymentRevision", 0)), "publish");
        var published = page("page=1&status=published");
        assertEquals(1, published.path("total").asInt());
        assertEquals(id, published.at("/items/0/id").asText());
        assertEquals("published", published.at("/items/0/status").asText());
        assertEquals(2, page("page=1&status=pending_publish").path("total").asInt());
        store.save(owner.principal(), id, 1L, "edit", definition("Changed", "New task"));
        assertEquals(0, page("page=1&status=published").path("total").asInt());
        assertEquals(0, page("page=1&search=%25_%21").path("total").asInt());
        var changed = page("page=1&search=task&status=pending_publish");
        assertEquals(1, changed.path("total").asInt());
        assertEquals(1, changed.at("/items/0/publishedVersion").asInt());
        assertEquals(2, changed.at("/items/0/currentDraftRevision").asInt());
        assertEquals("pending_publish", changed.at("/items/0/status").asText());
    }

    @Test
    void rejectsMixedModesInvalidParametersAndUnauthenticatedPages() throws Exception {
        for (var query : List.of("page=0", "page=100001", "pageSize=0", "pageSize=101", "page=2.5")) {
            var bad = http.call("GET", PATH + query, null);
            assertEquals(400, bad.statusCode(), query);
            assertEquals("INVALID_APPLICATION_PAGE", http.json(bad).path("code").asText());
        }
        for (var query : List.of("cursor=abc", "limit=1", "status=draft", "sort=time", "source=invalid",
                "workspaceId=other", "search=" + "x".repeat(121))) {
            var bad = http.call("GET", PATH + "page=1&" + query, null);
            assertEquals(400, bad.statusCode(), query);
            assertEquals("INVALID_APPLICATION_QUERY", http.json(bad).path("code").asText());
        }
        http.resetClient();
        assertEquals(401, http.call("GET", PATH + "page=2", null).statusCode());
    }
}
