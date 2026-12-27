package io.agentstudio.platform.channels;

import static io.agentstudio.platform.persistence.Jdbc.fail;

import io.agentstudio.platform.validation.DirectoryPageSize;

import java.util.Map;
import java.util.Set;

/** Shared wire format for owner-scoped workbench lists. */
record ExperienceDirectoryQuery(String search, String status, int page, int pageSize) {
    static ExperienceDirectoryQuery customHomes(Map<String, String> query) {
        if (!"mobile_home".equals(query.get("kind"))
                || !"custom".equals(query.get("scope"))
                || !Set.of("kind", "scope", "search", "status", "page", "pageSize")
                        .containsAll(query.keySet())
                || !Set.of("all", "published", "draft").contains(query.getOrDefault("status", "all")))
            throw fail(400, "INVALID_MOBILE_HOME_QUERY");
        return parse(query, "INVALID_MOBILE_HOME_PAGE");
    }

    static ExperienceDirectoryQuery experiences(Map<String, String> query) {
        if (!Set.of("search", "status", "page", "pageSize").containsAll(query.keySet())
                || !Set.of("all", "published", "draft", "offline")
                        .contains(query.getOrDefault("status", "all")))
            throw fail(400, "INVALID_EXPERIENCE_QUERY");
        return parse(query, "INVALID_EXPERIENCE_PAGE");
    }

    static ExperienceDirectoryQuery previewSessions(Map<String, String> query) {
        if (query.isEmpty() || !Set.of("page", "pageSize").containsAll(query.keySet()))
            throw fail(400, "INVALID_QUERY");
        return parse(query, "INVALID_EXPERIENCE_PAGE");
    }

    private static ExperienceDirectoryQuery parse(Map<String, String> query, String error) {
        String search = query.getOrDefault("search", "");
        if (search.codePointCount(0, search.length()) > 120) throw fail(400, error);
        return new ExperienceDirectoryQuery(
                search,
                query.getOrDefault("status", "all"),
                positive(query.getOrDefault("page", "1"), 100000, error),
                positive(query.getOrDefault("pageSize", DirectoryPageSize.DEFAULT_TEXT), DirectoryPageSize.MAX, error));
    }

    private static int positive(String value, int max, String error) {
        if (!value.matches("[1-9][0-9]{0,5}") || Integer.parseInt(value) > max)
            throw fail(400, error);
        return Integer.parseInt(value);
    }

    long offset() {
        return (long) (page - 1) * pageSize;
    }

    static String pattern(String value) {
        return "%" + value.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
    }
}
