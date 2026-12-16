package io.agentstudio.mcp.gateway;

import io.agentstudio.mcp.identity.ResourceTestScope;

import java.net.URI;
import java.util.Set;

/** Immutable descriptor of a management test. It grants no Agent runtime permission. */
public record ManagementBinding(
        ResourceTestScope scope,
        URI endpoint,
        Gateway.Catalog catalog,
        Set<String> approvedTools,
        ToolSources.Source source) {}
