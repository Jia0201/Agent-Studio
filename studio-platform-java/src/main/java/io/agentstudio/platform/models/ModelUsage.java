package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;

/** Summaries of recorded provider usage; absent measurements remain null, not zero. */
final class ModelUsage {
    static final List<String> FIELDS =
            List.of(
                    "inputTokens",
                    "outputTokens",
                    "totalTokens",
                    "cacheTokens",
                    "reasoningTokens",
                    "images",
                    "audioSeconds",
                    "videoSeconds");

    static JsonNode report(ModelConversations m, Accounts.Actor a, Map<String, String> query)
            throws Exception {
        long from = timestamp(query.get("from"), 0),
                to = timestamp(query.get("to"), Long.MAX_VALUE);
        if (from > to) throw fail(400, "INVALID_DATE_RANGE");
        var records = m.db.read(c -> ModelAttempts.records(c, a, query, from, to));
        var report = ModelConversations.object().put("limit", 10000);
        report.set("records", records);
        report.set("summary", summary(records));
        var grouped = new TreeMap<String, ArrayNode>(Comparator.reverseOrder());
        for (var record : records)
            grouped.computeIfAbsent(
                            record.path("createdAt").asText().substring(0, 10),
                            key -> ConfigurationStore.JSON.createArrayNode())
                    .add(record);
        var series = report.putArray("series");
        grouped.forEach((day, rows) -> series.add(summary(rows).put("day", day)));
        return report;
    }

    static long timestamp(String text, long fallback) {
        if (text == null) return fallback;
        try {
            return Instant.parse(text).toEpochMilli();
        } catch (Exception e) {
            throw fail(400, "INVALID_DATE");
        }
    }

    static ObjectNode summary(ArrayNode records) {
        var result = ModelConversations.object().put("requests", records.size());
        int successes = 0, unknown = 0;
        for (var r : records) {
            if (r.path("status").asText().equals("succeeded")) successes++;
            if (r.path("usage").path("totalTokens").isMissingNode()
                    || r.path("usage").path("totalTokens").isNull()) unknown++;
        }
        result.put("successes", successes).put("unknown", unknown);
        var missing = result.putObject("missingByField");
        for (String key : FIELDS) {
            BigDecimal total = BigDecimal.ZERO;
            int count = 0;
            for (var r : records) {
                var value = r.path("usage").path(key);
                String raw = value.asText();
                boolean seconds = key.equals("audioSeconds") || key.equals("videoSeconds");
                if (value.isTextual()
                        && raw.length() <= 128
                        && raw.matches(seconds ? "[0-9]+(?:\\.[0-9]+)?" : "[0-9]+")) {
                    total = total.add(new BigDecimal(raw));
                    count++;
                }
            }
            if (count == 0) result.putNull(key);
            else result.put(key, total.stripTrailingZeros().toPlainString());
            missing.put(key, records.size() - count);
        }
        return result;
    }

    static String csv(JsonNode report) {
        var out =
                new StringBuilder(
                        "runId,attemptId,model,status,inputTokens,outputTokens,totalTokens,createdAt\r\n");
        for (var r : report.path("records")) {
            var fields = new ArrayList<String>();
            for (String key : List.of("id", "attemptId", "model", "status"))
                fields.add(cell(r.path(key).asText()));
            for (String key : List.of("inputTokens", "outputTokens", "totalTokens"))
                fields.add(
                        cell(
                                r.path("usage").path(key).isNull()
                                        ? ""
                                        : r.path("usage").path(key).asText("")));
            fields.add(cell(r.path("createdAt").asText()));
            out.append(String.join(",", fields)).append("\r\n");
        }
        return out.toString();
    }

    static String cell(String value) {
        if (value.matches("^[=+@\\-].*")) value = "'" + value;
        return "\"" + value.replace("\"", "\"\"") + "\"";
    }
}
