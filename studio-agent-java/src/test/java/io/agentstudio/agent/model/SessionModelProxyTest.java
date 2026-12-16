package io.agentstudio.agent.model;

import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

final class SessionModelProxyTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test void mediaGoesOnlyToCurrentUserInEachProviderFormat() throws Exception {
        var media = JSON.createArrayNode();
        media.addObject().put("name", "page.png").put("mimeType", "image/png").put("contentBase64", "YWJj");
        media.addObject().put("name", "正文.pdf").put("mimeType", "application/pdf").put("contentBase64", "ZGVm");
        for (boolean responses : new boolean[]{true, false}) {
            String key = responses ? "input" : "messages";
            var body = JSON.createObjectNode();
            var messages = body.putArray(key);
            messages.addObject().put("role", "user").put("content", "old");
            messages.addObject().put("role", "user").put("content", "now");
            messages.addObject().put("role", "tool").put("content", "observation");
            var sent = JSON.readTree(SessionModelProxy.attach(body.toString(), media, responses)).get(key);
            assertEquals(messages.get(0), sent.get(0));
            assertEquals(messages.get(2), sent.get(2));
            var parts = sent.at("/1/content");
            assertEquals("now", parts.at("/0/text").asText());
            assertEquals("data:image/png;base64,YWJj", parts.at(responses ? "/1/image_url" : "/1/image_url/url").asText());
            assertEquals("data:application/pdf;base64,ZGVm", parts.at(responses ? "/2/file_data" : "/2/file/file_data").asText());
            assertEquals("正文.pdf", parts.at(responses ? "/2/filename" : "/2/file/filename").asText());
            assertEquals(responses ? "input_file" : "file", parts.at("/2/type").asText());
        }
    }
}
