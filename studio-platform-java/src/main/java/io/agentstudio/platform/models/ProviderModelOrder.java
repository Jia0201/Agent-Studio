package io.agentstudio.platform.models;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;

/** Sort keys only. Equal keys keep the provider's original order across pages. */
record ProviderModelOrder(String id, long time, long snapshot, int major, int minor, int patch) {
    static final Comparator<ProviderModelOrder> NEWEST_FIRST = Comparator
            .comparingLong(ProviderModelOrder::time)
            .thenComparingLong(ProviderModelOrder::snapshot)
            .thenComparingInt(ProviderModelOrder::major)
            .thenComparingInt(ProviderModelOrder::minor)
            .thenComparingInt(ProviderModelOrder::patch)
            .reversed();

    private static final List<String> TIME_FIELDS = List.of(
            "created", "created_at", "createdAt", "createTime", "create_time", "release_date");
    private static final Pattern DATE = Pattern.compile(
            "(?<!\\d)(20\\d{2})[-_.]?(\\d{2})[-_.]?(\\d{2})(?!\\d)");
    // Exclude size and context suffixes such as 72B and 128K.
    private static final Pattern VERSION = Pattern.compile(
            "(?i)(?<!\\d)(\\d{1,3})(?:[.-](\\d{1,3}))?(?:[.-](\\d{1,3}))?(?!\\d|[bkmt]\\b)");

    static ProviderModelOrder from(String id, JsonNode model) {
        long snapshot = 0;
        var date = DATE.matcher(id);
        String family = id;
        if (date.find()) {
            family = id.substring(0, date.start());
            try {
                snapshot = LocalDate.of(Integer.parseInt(date.group(1)), Integer.parseInt(date.group(2)),
                                Integer.parseInt(date.group(3)))
                        .atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli();
            } catch (DateTimeException ignored) {
                // An invalid calendar date in an ID is not a release timestamp.
            }
        }
        long time = timestamp(model);
        if (time == 0) time = snapshot;
        var version = VERSION.matcher(family);
        if (!version.find()) return new ProviderModelOrder(id, time, snapshot, 0, 0, 0);
        return new ProviderModelOrder(id, time, snapshot, Integer.parseInt(version.group(1)),
                version.group(2) == null ? 0 : Integer.parseInt(version.group(2)),
                version.group(3) == null ? 0 : Integer.parseInt(version.group(3)));
    }

    private static long timestamp(JsonNode model) {
        for (String field : TIME_FIELDS) {
            String value = model.path(field).asText("");
            if (value.isBlank() || value.length() > 64) continue;
            try {
                if (value.chars().allMatch(Character::isDigit)) {
                    long epoch = Long.parseLong(value);
                    if (epoch > 0 && epoch <= 9_999_999_999_999L)
                        return epoch < 100_000_000_000L ? epoch * 1000 : epoch;
                } else if (value.length() == 10) {
                    return LocalDate.parse(value).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli();
                } else {
                    return Instant.parse(value).toEpochMilli();
                }
            } catch (DateTimeException | ArithmeticException | NumberFormatException ignored) {
                // Optional vendor metadata must not prevent a valid model from being listed.
            }
        }
        return 0;
    }
}
