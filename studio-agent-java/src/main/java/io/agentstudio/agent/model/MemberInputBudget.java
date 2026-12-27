package io.agentstudio.agent.model;

import com.fasterxml.jackson.databind.JsonNode;
import com.knuddels.jtokkit.Encodings;
import com.knuddels.jtokkit.api.Encoding;
import com.knuddels.jtokkit.api.EncodingType;

/** Common text budget across providers, evaluated after retrieval and before attaching binary media. */
final class MemberInputBudget {
    private MemberInputBudget() {}

    private static final class Tokenizer {
        static final Encoding ENCODING = Encodings.newLazyEncodingRegistry().getEncoding(EncodingType.O200K_BASE);
    }

    static void check(JsonNode body, Integer limit) throws ModelFailure {
        if (limit == null) return;
        long count = 0;
        for (var message : body.path("messages")) {
            count += tokens(message.path("role")) + tokens(message.path("name"));
            count += tokens(message.path("tool_calls")) + tokens(message.path("tool_call_id"));
            var content = message.path("content");
            if (content.isArray()) {
                for (var part : content) count += tokens(part.isTextual() ? part : part.path("text"));
            } else {
                count += tokens(content);
            }
            if (count > limit) throw new ModelFailure("INPUT_TOKEN_LIMIT");
        }
        if (count + tokens(body.path("tools")) > limit) throw new ModelFailure("INPUT_TOKEN_LIMIT");
    }

    private static long tokens(JsonNode value) {
        if (value.isMissingNode() || value.isNull()) return 0;
        return Tokenizer.ENCODING.countTokensOrdinary(value.isTextual() ? value.textValue() : value.toString());
    }
}
