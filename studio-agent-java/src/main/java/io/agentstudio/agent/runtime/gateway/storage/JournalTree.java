package io.agentstudio.agent.runtime.gateway.storage;

import com.fasterxml.jackson.core.JsonPointer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.LinkedHashMap;
import java.util.Map;

/** Preserve numeric node types which a plain JSON round trip would coerce, without Java type metadata. */
record JournalTree(JsonNode value, Map<String, NumberValue> overrides) {
    private record NumberValue(String kind, String text) {
        JsonNode restore() {
            var factory = JsonNodeFactory.instance;
            return switch (kind) {
                case "BIG_DECIMAL" -> factory.numberNode(new BigDecimal(text));
                case "BIG_INTEGER" -> factory.numberNode(new BigInteger(text));
                case "LONG" -> factory.numberNode(Long.parseLong(text));
                case "FLOAT" -> factory.numberNode(Float.parseFloat(text));
                case "SHORT" -> factory.numberNode(Short.parseShort(text));
                default -> throw new IllegalStateException("RUNTIME_NUMBER_INVALID");
            };
        }
    }

    static JournalTree of(JsonNode value) {
        if (value == null) return null;
        var metadata = new LinkedHashMap<String, NumberValue>();
        collect(value, JsonPointer.empty(), metadata);
        return new JournalTree(value, metadata);
    }

    private static void collect(JsonNode node, JsonPointer path, Map<String, NumberValue> metadata) {
        if (node.isObject()) {
            node.properties().forEach(field ->
                    collect(field.getValue(), path.appendProperty(field.getKey()), metadata));
        } else if (node.isArray()) {
            for (int i = 0; i < node.size(); i++) collect(node.get(i), path.appendIndex(i), metadata);
        } else if (node.isNumber()) {
            if (node.isFloatingPointNumber() && !node.isBigDecimal() && !Double.isFinite(node.doubleValue()))
                throw new IllegalStateException("RUNTIME_NUMBER_INVALID");
            if (!node.isInt() && !node.isDouble()) {
                var kind = node.isShort() ? "SHORT" : node.numberType().name();
                metadata.put(path.toString(), new NumberValue(kind, node.asText()));
            }
        }
    }

    JsonNode restore() {
        for (var field : overrides.entrySet()) {
            var path = JsonPointer.compile(field.getKey());
            var number = field.getValue().restore();
            if (path.matches()) return number;
            var parent = value.at(path.head());
            if (parent instanceof ObjectNode object)
                object.set(path.last().getMatchingProperty(), number);
            else if (parent instanceof ArrayNode array)
                array.set(path.last().getMatchingIndex(), number);
            else throw new IllegalStateException("RUNTIME_NUMBER_PATH_INVALID");
        }
        return value;
    }

    @Override public String toString() { return "JournalTree[protected]"; }
}
