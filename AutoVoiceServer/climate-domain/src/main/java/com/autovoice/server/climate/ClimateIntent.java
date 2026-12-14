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
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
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
                || !validSteps(actions)) return Optional.empty();
        return Optional.of(Intent.of("1.0", "climate", "apply",
                Map.of("actions", SlotValue.stringValue(actions.toString())), score, "rexuninlu", null));
    }

    /** A scoped legacy target must never degrade to the current sync default. */
    public static Optional<Intent> normalizeTarget(Intent intent) {
        var slots = intent.slots();
        var target = slots.get("temperature");
        var zone = slots.get("zone");
        if (target == null || !"number".equals(target.type()) || !(target.value() instanceof Number n)
                || !"celsius".equals(target.unit()) || n.doubleValue() != n.intValue()
                || slots.size() != (zone == null ? 1 : 2)) return Optional.empty();
        var step = JSON.createObjectNode().put("op", "temperature").put("value", n.intValue());
        if (zone != null) {
            if (!"enum".equals(zone.type()) || zone.unit() != null || !(zone.value() instanceof String name))
                return Optional.empty();
            step.put("zone", name);
        }
        if (!valid(step)) return Optional.empty();
        return Optional.of(Intent.of(intent.schemaVersion(), "climate", "apply",
                Map.of("actions", SlotValue.stringValue(JSON.createArrayNode().add(step).toString())),
                intent.confidence(), intent.source(), intent.rawSemantic()));
    }

    public static boolean validSlots(Map<String, SlotValue> slots) {
        if (slots == null || slots.size() != 1) return false;
        var slot = slots.get("actions");
        if (slot == null || !"string".equals(slot.type()) || slot.unit() != null
                || !(slot.value() instanceof String encoded) || encoded.length() > 2048) return false;
        try { return validSteps(JSON.readTree(encoded)); }
        catch (IOException malformed) { return false; }
    }

    private static boolean validSteps(JsonNode actions) {
        if (!actions.isArray() || actions.isEmpty() || actions.size() > SCHEMA.get("maxItems").asInt())
            return false;
        for (var action : actions) if (!valid(action)) return false;
        return true;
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
