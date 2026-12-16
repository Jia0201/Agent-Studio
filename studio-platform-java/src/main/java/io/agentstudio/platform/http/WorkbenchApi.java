package io.agentstudio.platform.http;

import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.platform.channels.ExternalAgentApi;
import io.agentstudio.platform.identity.AccountApi;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.models.ModelApi;
import io.agentstudio.platform.transport.HttpApi;
import io.agentstudio.platform.transport.HttpApi.Result;

import java.util.List;

/** Dispatch by identity boundary. All admin handlers receive an authenticated workspace actor. */
public record WorkbenchApi(
        AccountApi identity,
        DirectoryRoutes directories,
        ResourceRoutes resources,
        ConsumerRoutes consumers,
        List<AuthenticatedRoute> modules,
        ModelApi models,
        ExternalAgentApi externalAgents) {

    public WorkbenchApi {
        modules = List.copyOf(modules);
    }

    @FunctionalInterface
    public interface AuthenticatedRoute {
        Result handle(HttpExchange exchange, Accounts.Actor actor) throws Exception;
    }

    Result handle(HttpExchange exchange) throws Exception {
        var channel = consumers.handle(exchange);
        if (channel != null) return channel;

        identity.csrf(exchange);
        String path = exchange.getRequestURI().getPath().substring(4);
        var query = HttpApi.query(exchange.getRequestURI().getRawQuery());
        String[] segments = path.split("/");
        var entry = directories.entry();
        var session = identity.session(exchange, path, entry == null ? null : entry::read);
        if (session != null) return session;

        if (exchange.getRequestMethod().equals("GET")) {
            var page = directories.handle(exchange, path, segments, query);
            if (page != null) return page;
        }

        var actor = identity.actor(exchange);
        for (var module : modules) {
            var result = module.handle(exchange, actor);
            if (result != null) return result;
        }
        if (models != null && ModelApi.owns(path)) return models.handle(exchange, actor);

        var account = identity.handle(exchange, actor, path, segments);
        if (account != null) return account;
        var resource = resources.handle(exchange, actor, path, segments, query);
        if (resource != null) return resource;
        var page = directories.handleAuthenticated(exchange, actor);
        if (page != null) return page;
        throw fail(501, "API_NOT_MIGRATED");
    }
}
