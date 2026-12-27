package com.autovoice.server.climate;

import com.autovoice.server.contracts.SlotValue;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.Map;

final class ClimateSlots {
    static final ObjectMapper JSON = new ObjectMapper()
            .enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final JsonNode SCHEMA = loadSchema();

    private static JsonNode loadSchema() {
        try (var in = ClimateSlots.class.getResourceAsStream("/climate-actions.schema.json")) {
            return JSON.readTree(in);
        } catch (IOException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    static boolean validSlots(Map<String, SlotValue> slots) {
        if (slots == null || slots.size() != 1) return false;
        var slot = slots.get("actions");
        if (slot == null || !"string".equals(slot.type()) || slot.unit() != null
                || !(slot.value() instanceof String encoded) || encoded.length() > 2048) return false;
        try { return validSteps(JSON.readTree(encoded)); }
        catch (IOException malformed) { return false; }
    }

    static boolean validSteps(JsonNode actions) {
        if (!actions.isArray() || actions.isEmpty() || actions.size() > SCHEMA.get("maxItems").asInt())
            return false;
        for (var action : actions) if (!valid(action)) return false;
        return true;
    }

    static boolean valid(JsonNode action) {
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
