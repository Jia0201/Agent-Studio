package io.agentstudio.platform.execution;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentstudio.platform.http.PlatformServer;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.resources.Resources;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Optional process boundary. Never pass SQL credentials or browser identity to the data plane. */
public final class StrategyDataPlaneCheck {
    private StrategyDataPlaneCheck() {}

    public static void run(Resources resources, ConfigurationStore store, JsonNode compiled,
            JsonNode policy, String endpoint) throws Exception {
        String token = Passwords.token();
        Path directory = Files.createTempDirectory("studio-strategy-exercise-");
        try (var service = new PlatformServer(0,store,Map.of())) {
            service.modelCredentials(new InternalModelAccess(resources,token));
            service.start();
            var launch = new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),
                    "-XX:TieredStopAtLevel=1","-XX:ActiveProcessorCount=3","-Djava.awt.headless=true",
                    "-Duser.home="+directory,"-cp",System.getenv("STUDIO_FIXTURE_DP_CP"),
                    "io.agentscope.builder.web.catalog.StrategyDataPlane").directory(directory.toFile());
            launch.environment().clear();
            launch.environment().putAll(Map.of("STUDIO_ENV","test","HOME",directory.toString(),
                    "STUDIO_PLATFORM_RESOURCE_URL","http://127.0.0.1:"+service.port(),
                    "STUDIO_PLATFORM_RESOURCE_TOKEN",token,"STUDIO_MODEL_ALLOWED_ENDPOINTS",endpoint));
            var log = directory.resolve("events.log");
            launch.redirectErrorStream(true).redirectOutput(log.toFile());
            var process = launch.start();
            try {
                try (var pipe = process.getOutputStream()) {
                    ConfigurationStore.JSON.writeValue(pipe,compiled);
                }
                assertTrue(process.waitFor(100,TimeUnit.SECONDS),"Data plane timed out");
                if (process.exitValue()!=0) {
                    // Report only the exception class and source code location.
                    try (var lines = Files.lines(log)) {
                        lines.filter(l -> l.startsWith("Caused by: ") || l.startsWith("Exception in thread ")
                                        || l.trim().startsWith("at io.agentstudio.agent.")
                                        || l.trim().startsWith("at io.agentscope.builder.web.catalog."))
                                .limit(15).map(l -> l.replaceFirst("^Caused by: ","").split(": ",2)[0])
                                .forEach(System.err::println);
                    }
                    fail("Data plane exited with code " + process.exitValue());
                }
                try (var lines = Files.lines(log)) {
                    String data = lines.filter(l -> l.startsWith("PLAN_RECEIPTS ")).findFirst().orElseThrow();
                    var events = ConfigurationStore.JSON.readTree(data.substring("PLAN_RECEIPTS ".length()));
                    assertEquals(2,events.size());
                    for(int i=0;i<2;i++){
                        var mapped = LegacyExecutionProjection.event(ConfigurationStore.JSON.createObjectNode(),
                                "fixture",events.get(i),policy);
                        assertEquals("tool.operation.succeeded",mapped.path("eventType").asText());
                        var progress = mapped.at("/payload/studioProgress");
                        assertEquals(1,progress.path("revision").asInt());
                        assertEquals(1,progress.path("total").asInt());
                        assertEquals(i,progress.path("completed").asInt(-1));
                    }
                }
            } finally {
                if (process.isAlive()) process.destroyForcibly().waitFor(10,TimeUnit.SECONDS);
            }
        } finally {
            try (var files=Files.walk(directory)) {
                for(var file:files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(file);
            }
        }
    }
}
