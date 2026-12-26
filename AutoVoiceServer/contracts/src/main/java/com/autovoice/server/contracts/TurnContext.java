package com.autovoice.server.contracts;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.BiConsumer;
import java.util.function.Predicate;

import static com.autovoice.server.contracts.DialogueJson.*;

/** Input-time evidence only. No client-controlled role, tool call, execution grant or session mutation. */
public record TurnContext(String turnId, String focus, boolean navigationActive, Integer waypointCount,
                          Map<String, String> navigation, Climate climate, List<Exchange> history) {
    public static final String FIELD = "turnContext";
    public static final String CAPABILITY = "turn_context_v1";
    public static final String EDIT = "navigation_edit_v1";
    private static boolean navigationKey(String key) {
        return switch (key) {
            case "status", "expectation", "waypointCount", "lastAction", "pendingEdit", "focusedStop" -> true;
            default -> false;
        };
    }

    public record Exchange(String user, String assistant) {}

    /** Never forward arbitrary client strings as climate state. */
    public record Climate(String power, String driverCelsius) {
        static Climate read(JsonNode summary) {
            String power = summary.path("power").asText();
            String degrees = summary.path("driverCelsius").asText();
            if (!("on".equals(power) || "off".equals(power)) || !degrees.matches("[0-9]{1,2}(\\.[0-9])?"))
                return null;
            return new Climate(power, degrees);
        }
    }

    public TurnContext {
        navigation = Map.copyOf(navigation);
        history = List.copyOf(history);
    }

    public static TurnContext parse(Object raw, Object utteranceId) {
        var root = node(raw);
        if (root.toString().getBytes(StandardCharsets.UTF_8).length > 4096) throw bad("turn size");
        fields(root, "turnId", "focus", "domains", "history");
        String turn = text(root, "turnId", 128);
        if (!turn.matches("[A-Za-z0-9_.:-]+") || !turn.equals(utteranceId)) throw bad("turn binding");
        String focus = optionalId(root, "focus");
        var nav = new TreeMap<String, String>();
        var domains = root.path("domains");
        if (!domains.isObject()) throw bad("domains");
        domains.fields().forEachRemaining(domain -> {
            String name = id(domain.getKey());
            if (!domain.getValue().isObject()) throw bad("domain summary");
            domain.getValue().fields().forEachRemaining(entry -> {
                String key = id(entry.getKey());
                if (!entry.getValue().isTextual()) throw bad("summary value");
                if ("navigation".equals(name) && name.equals(focus) && navigationKey(key))
                    nav.put(key, entry.getValue().textValue());
                if ("navigation".equals(name) && name.equals(focus) && "draftRevision".equals(key)
                        && entry.getValue().textValue().matches("0|[1-9][0-9]{0,17}"))
                    nav.put(key, entry.getValue().textValue());
            });
        });
        var items = root.path("history");
        if (!items.isArray() || items.size() > 5) throw bad("turn history");
        var history = new ArrayList<Exchange>();
        for (JsonNode item : items) {
            fields(item, "user", "assistant");
            if (!item.path("user").isTextual() || !item.path("assistant").isTextual()) throw bad("exchange");
            history.add(new Exchange(item.get("user").textValue(), item.get("assistant").textValue()));
        }
        boolean active = "ACTIVE".equalsIgnoreCase(domains.path("navigation").path("status").asText());
        String count = domains.path("navigation").path("waypointCount").asText();
        Integer remaining = active && count.matches("[0-4]") ? Integer.valueOf(count) : null;
        return new TurnContext(turn, focus, active, remaining, nav, Climate.read(domains.path("climate")), history);
    }

    public TurnContext filtered(Predicate<String> allowed) {
        var clean = history.stream().filter(t -> allowed.test(t.user) && allowed.test(t.assistant)).toList();
        var nav = navigation.values().stream().allMatch(allowed) ? navigation : Map.<String,String>of();
        var ac = climate != null && allowed.test(climate.power) && allowed.test(climate.driverCelsius)
                ? climate : null;
        boolean active = navigationActive && allowed.test("ACTIVE");
        var count = active && waypointCount != null && allowed.test(waypointCount.toString()) ? waypointCount : null;
        return new TurnContext(turnId, focus, active, count, nav, ac, clean);
    }

    public static TurnContext from(SessionContext ctx) {
        return ctx != null && ctx.attrs().get(FIELD) instanceof TurnContext turn ? turn : null;
    }
}
