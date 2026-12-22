package io.agentstudio.platform.applications;

import static io.agentstudio.platform.applications.A2uiCardValidator.validate;

import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.platform.persistence.ConfigurationStore;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

class A2uiCardValidatorTest {
    private static final String CREATE =
            """
            {"version":"1.0","createSurface":{"surfaceId":"sales-card","catalogId":"https://a2ui.org/specification/v1_0/catalogs/basic/catalog.json","metadata":{"extensions":{"studioCard":{"primaryColor":"#154d69"}}}}}
            """
                    .strip();
    private static final String UPDATE =
            """
            {"version":"1.0","updateComponents":{"surfaceId":"sales-card","components":[%s]}}
            """
                    .strip();
    private static final String DATA =
            """
            {"version":"1.0","updateDataModel":{"surfaceId":"sales-card","path":"/","value":{"sales":"809"}}}
            """
                    .strip();
    private static final String COMPONENTS =
            """
            {"id":"root","component":"Card","child":"metrics"},{"id":"metrics","component":"Row","children":["sales","label"]},{"id":"sales","component":"Text","text":{"@path":"/sales"},"weight":60},{"id":"label","component":"Text","text":"营业额","weight":40}
            """
                    .strip();
    private static final List<String> ALLOWED = List.of("Card", "Row", "Column", "Text");

    private static String card(String components) {
        return String.join("\n", CREATE, UPDATE.formatted(components), DATA);
    }

    private static void rejects(String code, String raw, boolean generated) {
        var failure =
                assertThrows(
                        ConfigurationStore.Failure.class, () -> validate(raw, ALLOWED, generated));
        assertEquals(400, failure.status);
        assertEquals(code, failure.getMessage());
    }

    @Test
    void strictDocumentsKeepBindingsAndDesignMetadata() {
        var messages = validate(card(COMPONENTS), ALLOWED, true);
        assertEquals(3, messages.size());
        assertEquals(
                "#154d69",
                messages.get(0)
                        .at("/createSurface/metadata/extensions/studioCard/primaryColor")
                        .asText());
        assertEquals(
                "/sales", messages.get(1).at("/updateComponents/components/2/text/@path").asText());
        assertEquals(60, messages.get(1).at("/updateComponents/components/2/weight").asInt());
        var array = "[\n" + card(COMPONENTS).replace("\n", ",\n") + "\n]";
        assertEquals(messages, validate(array, null, true));
        assertEquals(messages, validate("{\"messages\":" + array + "}", null, false));
    }

    @Test
    void rejectsInvalidSecondLineAndTrailingOrDuplicateTokens() {
        String raw = card(COMPONENTS);
        for (String malformed :
                List.of(
                        CREATE + "\nnot-json",
                        raw + " {}",
                        raw + "\n[]",
                        raw.replace("\"weight\":60", "\"weight\":60,\"weight\":50"),
                        raw.replace("\"version\":\"1.0\"", "\"version\":\"v1.1\""),
                        raw.replace("v1_0", "custom"),
                        "[]",
                        "true",
                        "null",
                        "{}")) {
            rejects("INVALID_A2UI_JSONL", malformed, false);
        }
    }

    @Test
    void inspectsDecodedPathsAndMediaInLaterMessages() {
        String raw = card(COMPONENTS);
        rejects("UNSAFE_A2UI_PATH", raw.replace("/sales", "/constructor/anything"), true);
        rejects("UNSAFE_A2UI_PATH", raw.replace("\"sales\":", "\"__proto__\":"), true);
        rejects(
                "UNSAFE_A2UI_PATH",
                raw.replace("\"path\":\"/\"", "\"path\":\"/prototype/x\""),
                true);
        for (String value : List.of("java\\nscript:bad", "data:text/html,bad", "vbscript:bad")) {
            rejects("UNSAFE_A2UI_URL", raw.replace("809", value), true);
        }
    }

    @Test
    void checksTheWorkspaceAndBasicCatalogEvenForInlineComponents() {
        String inline =
                """
                {"createSurface":{"surfaceId":"card","catalogId":"basic","components":[{"id":"root","component":"Image","url":"https://example.org/a.png"}]}}
                """;
        assertEquals(1, validate(inline, null, false).size());
        rejects("A2UI_COMPONENT_NOT_ALLOWED", inline, false);
        rejects("A2UI_COMPONENT_NOT_ALLOWED", card(COMPONENTS.replace("Text", "Image")), true);
        rejects("INVALID_A2UI_COMPONENT", inline.replace("Image", "Html"), false);
        rejects(
                "INVALID_A2UI_COMPONENT",
                inline.replace("Image", "Text\",\"@catalogId\":\"other"),
                false);
        rejects(
                "UNSAFE_A2UI_URL",
                inline.replace("https://example.org/a.png", "file:///anything"),
                false);
    }

    @Test
    void checksGraphAcrossContainersAndTemplates() {
        for (String invalid :
                List.of(
                        COMPONENTS.replace("\"root\"", "\"missing\""),
                        COMPONENTS.replace("\"child\":\"metrics\"", "\"child\":\"unknown\""),
                        COMPONENTS.replace("[\"sales\",\"label\"]", "[\"sales\",\"root\"]"),
                        COMPONENTS.replace(
                                "[\"sales\",\"label\"]",
                                "{\"componentId\":\"metrics\",\"path\":\"/rows\"}"))) {
            rejects("INVALID_A2UI_REFERENCE", card(invalid), true);
        }
        String detached = card(COMPONENTS.replace("[\"sales\",\"label\"]", "[\"sales\"]"));
        rejects("INVALID_A2UI_REFERENCE", detached, true);
        assertEquals(3, validate(detached, ALLOWED, false).size());
        rejects("INVALID_A2UI_COMPONENT", card(COMPONENTS + "," + COMPONENTS), true);
        String tabs =
                """
                {"id":"root","component":"Tabs","tabs":[{"title":"详情","child":"detail"}]},{"id":"detail","component":"Modal","trigger":"trigger","content":"report"},{"id":"trigger","component":"Text","text":"查看"},{"id":"report","component":"List","children":{"componentId":"trigger","path":"/items"}}
                """
                        .strip();
        assertEquals(3, validate(card(tabs), null, true).size());
        var cycle = card(tabs.replace("\"content\":\"report\"", "\"content\":\"root\""));
        assertThrows(ConfigurationStore.Failure.class, () -> validate(cycle, null, true));
    }

    @Test
    void requiresOneCompleteGeneratedSurfaceButSupportsHandEditedAndLegacyCards() {
        String raw = card(COMPONENTS);
        String two = CREATE + "\n" + UPDATE.formatted(COMPONENTS);
        assertEquals(2, validate(two, ALLOWED, false).size());
        rejects("INVALID_A2UI_JSONL", two, true);
        rejects("INVALID_A2UI_JSONL", raw.replace(DATA, DATA.replace("sales-card", "other")), true);
        rejects("INVALID_A2UI_JSONL", raw.replace("\"path\":\"/\"", "\"path\":\"/total\""), true);
        rejects(
                "INVALID_A2UI_JSONL",
                raw.replace(DATA, DATA.replace("{\"sales\":\"809\"}", "null")),
                true);
        String oldIds = raw.replace("metrics", "sales-row");
        assertEquals(3, validate(oldIds, ALLOWED, false).size());
        rejects("INVALID_A2UI_COMPONENT", oldIds, true);
        String legacy =
                oldIds.replace(CREATE, CREATE.substring(0, CREATE.indexOf(",\"metadata\"")) + "}}")
                        .replace("v1_0", "v0_9")
                        .replace("\"1.0\"", "\"v0.9\"");
        assertEquals(3, validate(legacy, ALLOWED, false).size());
        rejects("INVALID_A2UI_JSONL", legacy, true);
    }

    @Test
    void checksRequiredGeneratedTextAndActionFields() {
        String plain =
                """
                {"id":"root","component":"Text","text":"订单"}
                """
                        .strip();
        rejects("INVALID_A2UI_COMPONENT", card(plain.replace("text", "title")), true);
        rejects("INVALID_A2UI_COMPONENT", card(plain.replace("\"订单\"", "{}")), true);
        rejects(
                "INVALID_A2UI_COMPONENT",
                card(COMPONENTS.replace("\"weight\":60", "\"weight\":\"60%\"")),
                true);
        String button =
                """
                {"id":"root","component":"Button","child":"title","action":{"event":{"name":"details"}}},{"id":"title","component":"Text","text":"详情"}
                """
                        .strip();
        assertEquals(3, validate(card(button), null, true).size());
        var failure =
                assertThrows(
                        ConfigurationStore.Failure.class,
                        () -> validate(card(button.replace("details", "  ")), null, true));
        assertEquals("INVALID_A2UI_COMPONENT", failure.getMessage());
    }

    @Test
    void enforcesLimitsAcrossMessages() {
        String many =
                IntStream.range(0, 117)
                        .mapToObj(
                                n ->
                                        "{\"id\":\"t"
                                                + n
                                                + "\",\"component\":\"Text\",\"text\":\"ok\"}")
                        .collect(Collectors.joining(","));
        rejects("INVALID_A2UI_JSONL", card(COMPONENTS) + "\n" + UPDATE.formatted(many), false);
        String deep = "[".repeat(33) + "1" + "]".repeat(33);
        rejects("INVALID_A2UI_JSONL", card(COMPONENTS).replace("\"809\"", deep), false);
        String surfaces =
                IntStream.range(0, 9)
                        .mapToObj(n -> card(COMPONENTS).replace("sales-card", "s" + n))
                        .collect(Collectors.joining("\n"));
        rejects("INVALID_A2UI_JSONL", surfaces, false);
    }
}
