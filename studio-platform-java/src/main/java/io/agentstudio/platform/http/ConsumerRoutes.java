package io.agentstudio.platform.http;

import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.platform.channels.ExperienceChannelApi;
import io.agentstudio.platform.channels.ExperienceConsumerApi;
import io.agentstudio.platform.channels.ExperienceEntryApi;
import io.agentstudio.platform.channels.MobileChannelApi;
import io.agentstudio.platform.transport.HttpApi;

/** These handlers enforce their channel's own identity before workbench cookies are considered. */
public record ConsumerRoutes(
        ExperienceEntryApi entry,
        ExperienceConsumerApi consumers,
        ExperienceChannelApi experience,
        MobileChannelApi mobile) {
    HttpApi.Result handle(HttpExchange exchange) throws Exception {
        if (entry != null) {
            var result = entry.handle(exchange);
            if (result != null) return result;
        }
        if (consumers != null) {
            var result = consumers.handlePublic(exchange);
            if (result != null) return result;
        }
        String path = exchange.getRequestURI().getPath();
        if (experience != null && ExperienceChannelApi.owns(path))
            return experience.handle(exchange);
        if (mobile != null && MobileChannelApi.owns(path)) return mobile.handleChannel(exchange);
        return null;
    }
}
