package com.autovoice.server.safety;

import com.autovoice.safety.ContentRules;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

/** A versioned addition to the immutable baseline. Terms are literals, never regular expressions. */
public record SafetyPolicy(long version, Mode semanticMode, List<String> words) {
    public enum Mode { ENFORCE, AUDIT }

    public SafetyPolicy {
        if (version < 0 || semanticMode == null || words == null || words.size() > 2000)
            throw new IllegalArgumentException("invalid policy");
        var seen = new HashSet<String>();
        String reserved = ContentRules.compact(ContentRules.REFUSAL);
        for (String word : words) {
            if (word == null || word.length() > 128 || word.chars().anyMatch(Character::isISOControl))
                throw new IllegalArgumentException("invalid word");
            String key = ContentRules.compact(word);
            int length = key.codePointCount(0, key.length());
            if (length < 2 || length > 64 || reserved.contains(key) || !seen.add(key))
                throw new IllegalArgumentException("invalid or duplicate word");
        }
        words = List.copyOf(words);
    }

    public static SafetyPolicy defaults() {
        return new SafetyPolicy(0, Mode.ENFORCE, List.of());
    }

    /** Reject null, missing, coerced or misspelled fields on both sides of the wire. */
    public static SafetyPolicy parse(String body) {
        try {
            return fromTree(JSON.readTree(body));
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            throw new IllegalArgumentException("invalid policy", invalid);
        }
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper()
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    static SafetyPolicy fromTree(JsonNode json) {
        if (json == null || !json.isObject() || json.size() != 3
                || !json.path("version").isIntegralNumber() || !json.path("version").canConvertToLong()
                || !json.path("semanticMode").isTextual() || !json.path("words").isArray()
                || json.path("words").size() > 2000)
            throw new IllegalArgumentException("invalid policy fields");
        var words = new ArrayList<String>();
        for (var item : json.path("words")) {
            if (!item.isTextual()) throw new IllegalArgumentException("invalid term");
            words.add(item.textValue());
        }
        return new SafetyPolicy(json.get("version").longValue(),
                Mode.valueOf(json.get("semanticMode").textValue()), words);
    }
}
