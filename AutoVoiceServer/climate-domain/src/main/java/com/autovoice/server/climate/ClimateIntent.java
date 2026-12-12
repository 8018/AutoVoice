package com.autovoice.server.climate;

import com.autovoice.server.contracts.Intent;
import com.autovoice.server.contracts.SlotValue;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.Map;
import java.util.Optional;

/** Accept only the closed action vocabulary in the shared wire contract. */
public final class ClimateIntent {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final JsonNode SCHEMA = loadSchema();

    private static JsonNode loadSchema() {
        try (var in = ClimateIntent.class.getResourceAsStream("/climate-actions.schema.json")) {
            return JSON.readTree(in);
        } catch (IOException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    public static Optional<Intent> decode(String response) throws IOException {
        JsonNode result = JSON.readTree(response);
        JsonNode actions = result.path("actions");
        double score = result.path("confidence").asDouble(-1);
        if (!result.path("confidence").isNumber() || !(score >= 0.45 && score <= 1)
                || !actions.isArray() || actions.isEmpty() || actions.size() > SCHEMA.get("maxItems").asInt())
            return Optional.empty();
        for (var action : actions) if (!valid(action)) return Optional.empty();
        return Optional.of(Intent.of("1.0", "climate", "apply",
                Map.of("actions", SlotValue.stringValue(actions.toString())), score, "rexuninlu", null));
    }

    private static boolean valid(JsonNode action) {
        if (!action.isObject() || action.size() != (action.has("zone") ? 3 : 2)) return false;
        for (var variant : SCHEMA.at("/items/oneOf")) {
            var fields = variant.get("properties");
            if (!fields.at("/op/const").equals(action.get("op"))) continue;
            if (action.has("zone") && !contains(fields.at("/zone/enum"), action.get("zone"))) return false;
            var rule = fields.get("value");
            var value = action.path("value");
            if (rule.has("enum")) return contains(rule.get("enum"), value);
            return value.isIntegralNumber() && value.canConvertToInt()
                    && value.intValue() >= rule.get("minimum").intValue()
                    && value.intValue() <= rule.get("maximum").intValue()
                    && !rule.at("/not/const").equals(value);
        }
        return false;
    }

    private static boolean contains(JsonNode choices, JsonNode value) {
        for (var choice : choices) if (choice.equals(value)) return true;
        return false;
    }
}
