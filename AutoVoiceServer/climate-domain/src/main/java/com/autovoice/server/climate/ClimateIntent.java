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
    private static final ObjectMapper JSON = ClimateSlots.JSON;

    public static Optional<Intent> decode(String response) throws IOException {
        JsonNode result = JSON.readTree(response);
        JsonNode actions = result.path("actions");
        double score = result.path("confidence").asDouble(-1);
        if (!result.path("confidence").isNumber() || !(score >= 0.45 && score <= 1)
                || !ClimateSlots.validSteps(actions)) return Optional.empty();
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
        if (!ClimateSlots.valid(step)) return Optional.empty();
        return Optional.of(Intent.of(intent.schemaVersion(), "climate", "apply",
                Map.of("actions", SlotValue.stringValue(JSON.createArrayNode().add(step).toString())),
                intent.confidence(), intent.source(), intent.rawSemantic()));
    }

    public static boolean validSlots(Map<String, SlotValue> slots) {
        return ClimateSlots.validSlots(slots);
    }
}
