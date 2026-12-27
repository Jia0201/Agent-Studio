package io.agentstudio.platform.channels;

import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.resources.AgentIconsApi;
import io.agentstudio.platform.transport.HttpApi;

/** The credential or its authorized session selects the icon, never a client-supplied asset ID. */
final class ChannelIcons {
    @FunctionalInterface
    interface SessionPresentation {
        JsonNode resolve(String sessionId) throws Exception;
    }

    private ChannelIcons() {}

    static HttpApi.Result handle(
            HttpExchange x,
            String prefix,
            AgentIconsApi icons,
            Accounts.Actor owner,
            JsonNode current,
            SessionPresentation sessions)
            throws Exception {
        var uri = x.getRequestURI();
        String path = uri.getPath();
        if (!path.endsWith("/icon")) return null;
        if (!x.getRequestMethod().equals("GET")) throw fail(405, "METHOD_NOT_ALLOWED");
        if (uri.getRawQuery() != null || !path.equals(uri.getRawPath()))
            throw fail(400, "INVALID_QUERY");
        var presentation = current;
        if (!path.equals(prefix + "/icon")) {
            var segments = path.substring(prefix.length()).split("/");
            if (segments.length != 4 || !segments[1].equals("sessions") || segments[2].isBlank())
                throw fail(404, "HOME_ICON_NOT_FOUND");
            presentation = sessions.resolve(segments[2]);
        }
        String id = presentation.at("/document/iconAssetId").textValue();
        if (id == null) throw fail(404, "HOME_ICON_NOT_FOUND");
        if (icons == null) throw fail(503, "ASSET_STORE_UNAVAILABLE");
        return icons.image(x, owner, id);
    }
}
