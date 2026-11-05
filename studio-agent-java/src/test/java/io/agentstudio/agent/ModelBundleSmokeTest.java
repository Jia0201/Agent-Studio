package io.agentstudio.agent;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Runs all three controlled adapters through the official ReAct agent during mvn test. */
class ModelBundleSmokeTest {
    @TempDir Path directory;

    @Test void officialAgentCanRunEveryBundledAdapter() throws Exception {
        ModelBundleSmoke.main(new String[]{directory.toString()});
    }
}
