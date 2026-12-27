package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;

import org.junit.jupiter.api.*;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

class SkillBuilderFilesTest {
    private final SkillWorkspaceApiTest workspace = new SkillWorkspaceApiTest();
    private final String key = id(), runtime = "exec_" + id().replace("-", ""), run = id();
    private final ObjectNode input = JSON.createObjectNode().put("deploymentId", id()).put("input", "生成清单");
    private SessionFiles files;
    private WorkspacePrincipal owner;

    @BeforeEach
    void setup() throws Exception {
        workspace.setup();
        var fixture = workspace.fixture;
        files = new SessionFiles(fixture.resources, fixture.api.blobs, false);
        owner = fixture.actor.principal();
    }

    @AfterEach
    void close() throws Exception {
        workspace.fixture.db.read(c -> {
            c.createStatement().execute("SHUTDOWN");
            return null;
        });
    }

    @Test
    void textExportsRequireTheScopedAdapterAndAreSeparateFromTheCandidate() throws Exception {
        var proposal = SkillBuilderProposal.prepare(input, null);
        var plan = (ObjectNode) JSON.readTree(SkillBuilderApiTest.INSTRUCTION);
        var item = plan.putArray("downloads").addObject().put("name", "examples.txt").put("text", "明天");
        assertThrows(Failure.class, () -> proposal.answer(plan.toString(), key));
        var batch = JSON.createArrayNode();
        var answer = proposal.answer(plan.toString(), key, batch);
        assertEquals(1, batch.size());
        assertEquals(6, batch.at("/0/size").asInt());
        assertFalse(answer.has("downloads"));
        assertEquals(proposal.answer(SkillBuilderApiTest.INSTRUCTION, key), answer);
        for (var name : List.of("../a.txt", "a.py", "a.zip", "a.pdf", " a.txt")) {
            item.put("name", name);
            assertThrows(Failure.class, () -> proposal.answer(plan.toString(), key, JSON.createArrayNode()));
        }
        item.put("name", "a.txt").put("text", "密钥=" + "x".repeat(24));
        assertThrows(Failure.class, () -> proposal.answer(plan.toString(), key, JSON.createArrayNode()));
        item.put("text", "明天").put("runId", id());
        assertThrows(Failure.class, () -> proposal.answer(plan.toString(), key, JSON.createArrayNode()));
        item.remove("runId");
        plan.withArray("downloads").add(item.deepCopy().put("name", "A.txt"));
        assertThrows(Failure.class, () -> proposal.answer(plan.toString(), key, JSON.createArrayNode()));
    }

    private ObjectNode write() {
        return JSON.createObjectNode().put("tenantId", owner.tenantId()).put("workspaceId", owner.workspaceId())
                .put("userId", owner.userId()).put("officialRuntimeSessionId", runtime).put("runId", run)
                .put("operationId", id()).put("action", "write").put("name", "清单.md").put("text", "测试");
    }

    @Test
    void onlyOneRunMayWriteDuringAClaimAndOnlyTheOwnerMayDownloadAfterSuccess() throws Exception {
        assertThrows(Failure.class, () -> files.beginSkillBuilder(owner, runtime, key, run));
        var artifact = new AtomicReference<String>();
        var otherOwners = List.of(new WorkspacePrincipal(id(), owner.workspaceId(), owner.userId()),
                new WorkspacePrincipal(owner.tenantId(), id(), owner.userId()),
                new WorkspacePrincipal(owner.tenantId(), owner.workspaceId(), id()));
        var builder = SkillBuilderApiTest.service(workspace.api, (actor, deployment, prompt, context, internalKey) -> {
            assertThrows(Failure.class, () -> files.beginSkillBuilder(owner, runtime, internalKey, run));
            for (var other : otherOwners)
                assertThrows(Failure.class, () -> files.beginSkillBuilder(other, runtime, key, run));
            assertTrue(files.beginSkillBuilder(owner, runtime, key, run).isEmpty());
            assertTrue(files.beginSkillBuilder(owner, runtime, key, run).isEmpty());
            assertTrue(files.inputs(owner, runtime, run).isEmpty());
            assertThrows(Failure.class, () -> files.beginSkillBuilder(owner, runtime, key, id()));
            String otherRuntime = "exec_" + id().replace("-", "");
            assertThrows(Failure.class, () -> files.beginSkillBuilder(owner, otherRuntime, key, run));
            assertThrows(Failure.class, () -> files.inputs(owner, otherRuntime, run));
            var operation = write();
            var result = SessionFileAccess.execute(files, operation);
            assertEquals(result, SessionFileAccess.execute(files, operation));
            ArrayNode output = (ArrayNode) result.get("artifacts");
            artifact.set(output.at("/0/id").asText());
            assertEquals(output, files.skillOutputs(owner, runtime, run, output));
            assertFalse(output.toString().contains("contentBase64"));
            var tampered = output.deepCopy();
            ((ObjectNode) tampered.get(0)).put("name", "other.md");
            assertThrows(Failure.class, () -> files.skillOutputs(owner, runtime, run, tampered));
            assertThrows(Failure.class, () -> files.skillOutputs(owner, runtime, id(), output));
            assertThrows(Failure.class, () -> files.download(owner, key, run, artifact.get()));
            return SkillBuilderApiTest.INSTRUCTION;
        });
        var first = builder.generate(workspace.fixture.actor, key, input);
        assertEquals(first, builder.generate(workspace.fixture.actor, key, input));
        assertEquals(1, workspace.fixture.writes.get());
        assertArrayEquals("测试".getBytes(StandardCharsets.UTF_8), files.download(owner, key, run, artifact.get()));
        assertThrows(Failure.class, () -> files.download(owner, id(), run, artifact.get()));
        assertThrows(Failure.class, () -> files.download(owner, key, id(), artifact.get()));
        for (var other : otherOwners)
            assertThrows(Failure.class, () -> files.download(other, key, run, artifact.get()));
        assertThrows(Failure.class, () -> files.inputs(owner, runtime, run));
        assertThrows(Failure.class, () -> SessionFileAccess.execute(files, write()));
        workspace.fixture.db.tx(c -> update(c,
                "UPDATE studio_org_space_member_view SET enabled=FALSE WHERE user_id=? AND space_id=?",
                owner.userId(), owner.workspaceId()));
        assertThrows(Failure.class, () -> files.download(owner, key, run, artifact.get()));
    }

    @Test
    void retainedRuntimeStillScopesEachDownloadToItsOwnRequestAndRun() throws Exception {
        String nextKey = id();
        String nextRun = id();
        var artifacts = new java.util.ArrayList<String>();
        for (String request : List.of(key, nextKey)) {
            String turn = key.equals(request) ? run : nextRun;
            var builder = SkillBuilderApiTest.service(workspace.api, (actor, deployment, prompt, context, token) -> {
                assertTrue(files.beginSkillBuilder(owner, runtime, request, turn).isEmpty());
                var operation = write().put("runId", turn).put("text", request);
                var output = SessionFileAccess.execute(files, operation).path("artifacts");
                artifacts.add(files.skillOutputs(owner, runtime, turn, output).at("/0/id").asText());
                return SkillBuilderApiTest.INSTRUCTION;
            });
            builder.generate(workspace.fixture.actor, request, input);
        }
        assertArrayEquals(key.getBytes(StandardCharsets.UTF_8), files.download(owner, key, run, artifacts.get(0)));
        assertArrayEquals(nextKey.getBytes(StandardCharsets.UTF_8), files.download(owner, nextKey, nextRun, artifacts.get(1)));
        assertThrows(Failure.class, () -> files.download(owner, nextKey, run, artifacts.get(0)));
        assertThrows(Failure.class, () -> files.download(owner, key, nextRun, artifacts.get(1)));
    }

    @Test
    void rejectedGenerationDoesNotReleaseTheTemporaryFile() throws Exception {
        var artifact = new AtomicReference<String>();
        var builder = SkillBuilderApiTest.service(workspace.api, (actor, deployment, prompt, context, internalKey) -> {
            files.beginSkillBuilder(owner, runtime, key, run);
            artifact.set(SessionFileAccess.execute(files, write()).at("/artifacts/0/id").asText());
            return "invalid";
        });
        assertThrows(Failure.class, () -> builder.generate(workspace.fixture.actor, key, input));
        assertNotNull(artifact.get());
        assertThrows(Failure.class, () -> files.download(owner, key, run, artifact.get()));
        assertThrows(Failure.class, () -> SessionFileAccess.execute(files, write()));
    }
}
