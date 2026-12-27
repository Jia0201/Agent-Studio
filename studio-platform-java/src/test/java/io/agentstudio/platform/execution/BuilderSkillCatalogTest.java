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
    @Test
    void missingCardReferenceDisablesOnlyCardDesign() throws Exception {
        var catalog = BuilderSkillCatalog.class;
        URL classes = catalog.getProtectionDomain().getCodeSource().getLocation();
        try (var isolated = new URLClassLoader(new URL[] {classes}, catalog.getClassLoader()) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (!name.equals(catalog.getName()) && !name.startsWith(catalog.getName() + "$"))
                    return super.loadClass(name, resolve);
                Class<?> loaded = findLoadedClass(name);
                if (loaded == null) loaded = findClass(name);
                if (resolve) resolveClass(loaded);
                return loaded;
            }

            @Override
            public InputStream getResourceAsStream(String name) {
                if (name.equals("builtin-skills/a2ui-builder/card-h5-adapt/references/mobile.md"))
                    return null;
                return super.getResourceAsStream(name);
            }
        }) {
            var type = isolated.loadClass(catalog.getName());
            var prompt = type.getMethod("compiledPrompt", String.class);
            for (String name : new String[] {"HOME", "SKILL"}) {
                Object value = type.getField(name).get(null);
                assertEquals(true, type.getMethod("available").invoke(value));
                assertTrue(prompt.invoke(value, "protocol").toString().contains("已挂载内置 Skill"));
            }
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
