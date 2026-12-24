package io.agentstudio.observability.service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Static OTLP attribute/value decoding, span classification, and timestamp/number helpers. */
final class OtlpValueCodec {
    private OtlpValueCodec() {}

    static Map<String, Object> buildOpenInferenceAttrs(
            String kind, String model, String provider, String toolName, String sessionId,
            long inTok, long outTok, long totTok) {
        Map<String, Object> m = new LinkedHashMap<>();
        String oiKind = switch (kind) {
            case "agent", "handoff" -> "AGENT";
            case "llm" -> "LLM";
            case "tool" -> "TOOL";
            case "guardrail" -> "GUARDRAIL";
            case "retriever" -> "RETRIEVER";
            case "embedding" -> "EMBEDDING";
            case "evaluation" -> "EVALUATOR";
            case "chain" -> "CHAIN";
            default -> "UNKNOWN";
        };
        m.put("openinference.span.kind", oiKind);
        if (model != null) m.put("llm.model_name", model);
        if (provider != null) m.put("llm.provider", provider);
        if (toolName != null) m.put("tool.name", toolName);
        if (sessionId != null) m.put("session.id", sessionId);
        if (inTok > 0) m.put("llm.token_count.prompt", inTok);
        if (outTok > 0) m.put("llm.token_count.completion", outTok);
        if (totTok > 0) m.put("llm.token_count.total", totTok);
        return m;
    }

    static String[] classifySpanKind(String name, Map<String, Object> attrs) {
        String rawOp = firstStr(attrs, "gen_ai.operation.name", "operation.name");
        String op = rawOp == null ? "" : rawOp.toLowerCase(Locale.ROOT);
        String rawOi = firstStr(attrs, "openinference.span.kind");
        String oiKind = rawOi == null ? "" : rawOi.toUpperCase(Locale.ROOT);
        boolean hasGenAi = attrs.keySet().stream().anyMatch(k -> k.startsWith("gen_ai."));
        boolean hasOi = !oiKind.isEmpty() || attrs.keySet().stream()
                .anyMatch(k -> k.startsWith("llm.") || k.startsWith("tool.") || k.startsWith("input.") || k.startsWith("output."));
        String source = (hasGenAi && hasOi) ? "mixed" : (hasOi ? "openinference" : "otel_genai");

        if ("AGENT".equals(oiKind) || Set.of("invoke_agent", "create_agent", "agent").contains(op)) return new String[]{"agent", source};
        if ("LLM".equals(oiKind) || Set.of("chat", "text_completion", "generate_content", "responses").contains(op)) return new String[]{"llm", source};
        if ("TOOL".equals(oiKind) || Set.of("execute_tool", "tool_call", "function").contains(op)) return new String[]{"tool", source};
        if ("GUARDRAIL".equals(oiKind) || Set.of("guardrail", "safety_check").contains(op)) return new String[]{"guardrail", source};
        if ("RETRIEVER".equals(oiKind) || Set.of("retrieve", "retrieval").contains(op)) return new String[]{"retriever", source};
        if ("EMBEDDING".equals(oiKind) || Set.of("embeddings", "embedding").contains(op)) return new String[]{"embedding", source};
        if ("EVALUATOR".equals(oiKind) || Set.of("evaluate", "evaluation").contains(op)) return new String[]{"evaluation", source};
        if (Set.of("handoff", "delegate", "transfer").contains(op) || name.toLowerCase(Locale.ROOT).contains("handoff")) return new String[]{"handoff", source};
        if ("CHAIN".equals(oiKind) || Set.of("invoke_workflow", "workflow", "plan").contains(op)) return new String[]{"chain", source};

        String lowered = name.toLowerCase(Locale.ROOT);
        if (lowered.contains("agent") || lowered.contains("runner") || lowered.contains("turn")) return new String[]{"agent", source};
        if (lowered.contains("chat") || lowered.contains("llm") || lowered.contains("model") || lowered.contains("generate")) return new String[]{"llm", source};
        if (lowered.contains("tool") || lowered.contains("mcp") || lowered.contains("function")) return new String[]{"tool", source};
        if (lowered.contains("guardrail")) return new String[]{"guardrail", source};
        if (lowered.contains("eval")) return new String[]{"evaluation", source};
        return new String[]{"unknown", source};
    }

    static String[] normalizeStatus(Map<String, Object> rawStatus) {
        if (rawStatus == null || rawStatus.isEmpty()) {
            return new String[]{"ok", null};
        }
        Object code = rawStatus.get("code");
        String msg = asStr(rawStatus.get("message"));
        String codeStr = code == null ? "" : String.valueOf(code);
        if ("2".equals(codeStr) || "STATUS_CODE_ERROR".equalsIgnoreCase(codeStr) || "ERROR".equalsIgnoreCase(codeStr)) {
            return new String[]{"error", msg};
        }
        if ("1".equals(codeStr) || "STATUS_CODE_OK".equalsIgnoreCase(codeStr) || "OK".equalsIgnoreCase(codeStr)) {
            return new String[]{"ok", msg};
        }
        return new String[]{"unset", msg};
    }

    static String decodeOtlpId(String raw, int byteLen) {
        if (raw == null || raw.isBlank()) {
            return UUID.randomUUID().toString().replace("-", "").substring(0, byteLen * 2);
        }
        String text = raw.trim();
        if (text.length() == byteLen * 2 && text.matches("^[0-9a-fA-F]+$")) {
            return text.toLowerCase(Locale.ROOT);
        }
        try {
            byte[] decoded = Base64.getDecoder().decode(text);
            if (decoded.length == byteLen) {
                return HexFormat.of().formatHex(decoded);
            }
        } catch (IllegalArgumentException ignored) {
            // Fall through to raw identifier
        }
        return text;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> asMap(Object obj) {
        return obj instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> asMapList(Object obj) {
        if (!(obj instanceof List<?> list)) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof Map<?, ?> m) {
                out.add((Map<String, Object>) m);
            }
        }
        return out;
    }

    static Map<String, Object> attrsToMap(Object raw) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (raw instanceof Map<?, ?> m) {
            for (Map.Entry<?, ?> e : m.entrySet()) {
                out.put(String.valueOf(e.getKey()), otlpAnyValue(e.getValue()));
            }
        } else if (raw instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> entry && entry.containsKey("key")) {
                    out.put(String.valueOf(entry.get("key")), otlpAnyValue(entry.get("value")));
                }
            }
        }
        return out;
    }

    static Object otlpAnyValue(Object val) {
        if (!(val instanceof Map<?, ?> m)) {
            return val;
        }
        if (m.containsKey("stringValue")) return m.get("stringValue");
        if (m.containsKey("intValue")) return parseLong(m.get("intValue"), 0L);
        if (m.containsKey("doubleValue")) return parseDouble(m.get("doubleValue"), 0.0);
        if (m.containsKey("boolValue")) return Boolean.TRUE.equals(m.get("boolValue")) || "true".equalsIgnoreCase(String.valueOf(m.get("boolValue")));
        if (m.containsKey("bytesValue")) return String.valueOf(m.get("bytesValue"));
        if (m.containsKey("arrayValue")) {
            List<Object> arr = new ArrayList<>();
            Object vals = asMap(m.get("arrayValue")).get("values");
            if (vals instanceof List<?> list) {
                for (Object item : list) arr.add(otlpAnyValue(item));
            }
            return arr;
        }
        if (m.containsKey("kvlistValue")) {
            return attrsToMap(asMap(m.get("kvlistValue")).get("values"));
        }
        return val;
    }

    static long nsToMs(Object raw, long fallbackMs) {
        if (raw == null) return fallbackMs;
        long v = parseLong(raw, Long.MIN_VALUE);
        if (v == Long.MIN_VALUE) return fallbackMs;
        if (v > 10_000_000_000_000L) return v / 1_000_000L;
        if (v > 10_000_000_000L) return v;
        return v * 1000L;
    }

    static long isoToMs(Object raw, long fallbackMs) {
        if (raw == null) return fallbackMs;
        if (raw instanceof Number n) return nsToMs(n.longValue(), fallbackMs);
        String s = String.valueOf(raw).trim();
        if (s.isEmpty()) return fallbackMs;
        try {
            return Instant.parse(s).toEpochMilli();
        } catch (Exception e) {
            return nsToMs(s, fallbackMs);
        }
    }

    static String asStr(Object val) {
        if (val == null) return null;
        String s = String.valueOf(val).trim();
        return s.isEmpty() ? null : s;
    }

    static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) return v;
        }
        return null;
    }

    static String firstStr(Map<String, Object> attrs, String... keys) {
        for (String k : keys) {
            Object v = attrs.get(k);
            if (v != null) {
                String s = String.valueOf(v).trim();
                if (!s.isEmpty()) return s;
            }
        }
        return null;
    }

    static Object firstObj(Map<String, Object> attrs, String... keys) {
        for (String k : keys) {
            Object v = attrs.get(k);
            if (v != null) return v;
        }
        return null;
    }

    static long firstLong(Map<String, Object> attrs, String... keys) {
        for (String k : keys) {
            Object v = attrs.get(k);
            if (v != null) {
                long parsed = parseLong(v, Long.MIN_VALUE);
                if (parsed != Long.MIN_VALUE) return parsed;
            }
        }
        return 0L;
    }

    static Double firstDouble(Map<String, Object> attrs, String... keys) {
        for (String k : keys) {
            Object v = attrs.get(k);
            if (v != null) {
                try {
                    double d = Double.parseDouble(String.valueOf(v));
                    if (Double.isFinite(d)) return d;
                } catch (NumberFormatException ignored) {}
            }
        }
        return null;
    }

    static long parseLong(Object raw, long fallback) {
        if (raw == null) return fallback;
        if (raw instanceof Number n) return n.longValue();
        try {
            return Long.parseLong(String.valueOf(raw).trim());
        } catch (NumberFormatException e) {
            try {
                return (long) Double.parseDouble(String.valueOf(raw).trim());
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
    }

    static double parseDouble(Object raw, double fallback) {
        if (raw == null) return fallback;
        if (raw instanceof Number n) return n.doubleValue();
        try {
            return Double.parseDouble(String.valueOf(raw).trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    static double round6(double v) {
        return Math.round(v * 1_000_000.0) / 1_000_000.0;
    }
}
