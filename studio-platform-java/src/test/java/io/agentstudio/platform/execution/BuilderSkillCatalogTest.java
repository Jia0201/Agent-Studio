package io.agentstudio.platform.execution;

import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.platform.persistence.ConfigurationStore.Failure;

import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.net.URL;
import java.net.URLClassLoader;

/** Test an incomplete release without touching the build, a running service or other tests. */
class BuilderSkillCatalogTest {
    private static final String PROPOSAL = "io.agentstudio.platform.applications.BuilderProposal";

    private static URLClassLoader withoutResource(String missing) {
        var catalog = BuilderSkillCatalog.class;
        URL classes = catalog.getProtectionDomain().getCodeSource().getLocation();
        return new URLClassLoader(new URL[] {classes}, catalog.getClassLoader()) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (!name.equals(catalog.getName()) && !name.startsWith(catalog.getName() + "$")
                        && !name.equals(BuiltinAgent.class.getName()) && !name.equals(PROPOSAL))
                    return super.loadClass(name, resolve);
                Class<?> loaded = findLoadedClass(name);
                if (loaded == null) loaded = findClass(name);
                if (resolve) resolveClass(loaded);
                return loaded;
            }

            @Override
            public InputStream getResourceAsStream(String name) {
                if (name.equals(missing)) return null;
                return super.getResourceAsStream(name);
            }
        };
    }

    private static void assertAvailable(Class<?> type, String... names) throws Exception {
        var prompt = type.getMethod("compiledPrompt", String.class);
        for (String name : names) {
            Object value = type.getField(name).get(null);
            assertEquals(true, type.getMethod("available").invoke(value));
            assertTrue(prompt.invoke(value, "protocol").toString().contains("已挂载内置 Skill"));
        }
    }

    @Test
    void missingHomeReferenceReturns503OnEveryAttemptAndIsolatesOtherBuilders() throws Exception {
        try (var isolated = withoutResource("builtin-skills/agent-builder/references/platform-capabilities.md")) {
            var home = isolated.loadClass(PROPOSAL).getDeclaredMethod("systemPrompt");
            home.setAccessible(true);
            // Both initial preload and a later send must receive the same recoverable failure.
            for (int attempt = 0; attempt < 2; attempt++) {
                var error = assertThrows(InvocationTargetException.class, () -> home.invoke(null));
                var failure = assertInstanceOf(Failure.class, error.getCause());
                assertEquals(503, failure.status);
                assertEquals("BUILDER_SKILLS_UNAVAILABLE", failure.getMessage());
            }
            assertAvailable(isolated.loadClass(BuilderSkillCatalog.class.getName()), "SKILL", "CARD");
        }
    }

    @Test
    void missingCardReferenceDisablesOnlyCardDesign() throws Exception {
        try (var isolated = withoutResource("builtin-skills/a2ui-builder/card-h5-adapt/references/mobile.md")) {
            var type = isolated.loadClass(BuilderSkillCatalog.class.getName());
            var prompt = type.getMethod("compiledPrompt", String.class);
            assertAvailable(type, "HOME", "SKILL");
            Object card = type.getField("CARD").get(null);
            assertEquals(false, type.getMethod("available").invoke(card));
            var error = assertThrows(InvocationTargetException.class, () -> prompt.invoke(card, "protocol"));
            var failure = assertInstanceOf(Failure.class, error.getCause());
            assertEquals(503, failure.status);
            assertEquals("BUILDER_SKILLS_UNAVAILABLE", failure.getMessage());
            for (String method : new String[] {"definitionFiles", "builtinSkillsMetadata"}) {
                var rejected = assertThrows(InvocationTargetException.class, () -> type.getMethod(method).invoke(card));
                assertInstanceOf(Failure.class, rejected.getCause());
            }
        }
    }
}
