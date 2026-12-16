package io.agentstudio.agent;

import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.model.spi.ModelProvider;
import io.agentstudio.agent.model.PinnedModelProvider;
import io.agentstudio.agent.observability.ModelEvidenceMiddleware;
import java.util.ServiceLoader;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExtensionRegistryTest {
    @Test void officialServiceCanDiscoverBothStudioExtensions() {
        assertTrue(ServiceLoader.load(ModelProvider.class).stream()
                .anyMatch(entry -> entry.type().equals(PinnedModelProvider.class)));
        assertTrue(ServiceLoader.load(MiddlewareBase.class).stream()
                .anyMatch(entry -> entry.type().equals(ModelEvidenceMiddleware.class)));
    }
}
