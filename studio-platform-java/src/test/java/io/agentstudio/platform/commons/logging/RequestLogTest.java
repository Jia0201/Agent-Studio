package io.agentstudio.platform.commons.logging;

import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.platform.config.PlatformConfiguration;

import org.junit.jupiter.api.Test;

import java.util.Map;

class RequestLogTest {
    @Test
    void productionPatternKeepsLettersButNeverAddsUntrustedLines() throws Exception {
        try (var config = getClass().getResourceAsStream("/logback-spring.xml")) {
            var context = new ch.qos.logback.classic.LoggerContext();
            var doc =
                    javax.xml.parsers.DocumentBuilderFactory.newInstance()
                            .newDocumentBuilder()
                            .parse(config);
            var pattern =
                    doc.getElementsByTagName("property")
                            .item(0)
                            .getAttributes()
                            .getNamedItem("value")
                            .getNodeValue();
            var layout = new ch.qos.logback.classic.PatternLayout();
            layout.setContext(context);
            layout.setPattern(pattern);
            layout.start();
            var event =
                    new ch.qos.logback.classic.spi.LoggingEvent(
                            "test",
                            context.getLogger("test"),
                            ch.qos.logback.classic.Level.INFO,
                            "platform_request\r\noperation=list outcome=ok",
                            null,
                            null);
            event.setMDCPropertyMap(Map.of("requestId", "request-id"));
            var rendered = layout.doLayout(event);
            assertEquals(1, rendered.lines().count());
            assertTrue(rendered.contains("requestId=request-id"));
            assertTrue(rendered.contains("platform_request operation=list outcome=ok"), rendered);
            layout.stop();
        }
    }

    @Test
    void hidesUnknownSegmentsAndUntrustedContent() {
        assertEquals(
                "/api/agents/:value/runs/:value/events",
                RequestLog.route("/api/agents/sensitiveName/runs/private123/events"));
        assertEquals("/api/:value", RequestLog.route("/api/user\nspoof"));
        assertEquals("/:value", RequestLog.route("/unknown"));
        assertEquals("/", RequestLog.route("/"));
    }

    @Test
    void thresholdIsCheckedAtStartupAndDoesNotEchoBadInput() {
        assertEquals(500, new PlatformConfiguration(Map.of()).slowRequestMillis());
        assertEquals(
                250,
                new PlatformConfiguration(Map.of("STUDIO_SLOW_REQUEST_MS", "250"))
                        .slowRequestMillis());
        for (var value : new String[] {"-5", "0", "4000000", "private-text"}) {
            var ex =
                    assertThrows(
                            IllegalArgumentException.class,
                            () ->
                                    new PlatformConfiguration(
                                                    Map.of("STUDIO_SLOW_REQUEST_MS", value))
                                            .slowRequestMillis());
            assertFalse(ex.getMessage().contains("private-text"));
        }
    }
}
