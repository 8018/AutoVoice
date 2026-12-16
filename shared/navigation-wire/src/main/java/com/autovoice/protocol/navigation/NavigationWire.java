package com.autovoice.protocol.navigation;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Wire invariants only. Neither decoding nor validation grants permission to execute. */
public final class NavigationWire {
    public static final String CAPABILITY = "navigation_proposal_v1";
    /** A rendered missing stop is answered with a targeted REFINE query after adoption. */
    public static final String REFINE_EXPECTATION_PREFIX = "refine-";
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,128}");
    private static final Set<String> LEGACY = keys("businessContext", "taskDialogVersion",
            "navigationSelectionId", "navigationTaskId", "navigationTaskRevision", "navigationInteractionId",
            "intent", "actionId", "actionExpiresAtMs", "dialogue");
    private static final Set<String> PREFERENCES = keys("DEFAULT", "AVOID_CONGESTION",
            "PREFER_HIGHWAYS", "AVOID_HIGHWAYS", "LESS_TOLLS", "FASTEST");
    private NavigationWire() {}

    public record Base(String taskId, long revision, String interactionId) {}
    public record Reference(String turnId, Base base, String expectationId) {}

    /** A null reference means an unrelated legacy frame. Malformed extensions always throw. */
    public static Reference parse(String type, Map<?, ?> payload) {
        boolean query = type.equals("navigation_query") || type.equals("navigation_query_result");
        boolean proposal = payload.containsKey("navigationProposal");
        boolean context = payload.containsKey("navigationContext");
        if (!query && !context && !proposal && !"navigation".equals(payload.get("kind"))) return null;
        for (String key : LEGACY) require(!payload.containsKey(key), key);
        if (proposal) {
            require(!context && (type.equals("reply") && "navigation".equals(payload.get("kind"))
                    || type.equals("audio_reply_end") && !payload.containsKey("kind")), "proposal envelope");
            for (String field : Arrays.asList("text", "speakText", "dataBase64", "inReplyToEventId"))
                require(!payload.containsKey(field), field);
            return resolution(object(payload, "navigationProposal"));
        }
        boolean input = type.equals("audio_start") || type.equals("text_request");
        boolean preview = type.equals("navigation_route_preview") || type.equals("navigation_route_preview_result");
        require(context && (input || preview || query), "navigationContext");
        Map<?, ?> ctx = object(payload, "navigationContext");
        Base base = base(ctx);
        if (base == null) {
            require(input, "continuation");
            exact(ctx, "turnId", "base");
        } else exact(ctx, "turnId", "base", "expectationId");
        var ref = new Reference(id(ctx, "turnId"), base, base == null ? null : id(ctx, "expectationId"));
        if (preview || query) id(payload, "operationId");
        if (query) query(type, payload, ref);
        return ref;
    }

    private static Base base(Map<?, ?> frame) {
        require(frame.containsKey("base"), "missing base");
        if (frame.get("base") == null) return null;
        var base = object(frame, "base");
        exact(base, "interactionId", "taskId", "revision");
        var revision = number(base, "revision");
        require(revision >= 1 && revision <= 9_007_199_254_740_991L && revision == Math.rint(revision), "revision");
        return new Base(id(base, "taskId"), (long) revision, id(base, "interactionId"));
    }

    private static void query(String type, Map<?, ?> fields, Reference ref) {
        id(fields, "sessionId");
        id(fields, "queryRef");
        String action = id(fields, "action");
        boolean refine = action.equals("REFINE");
        require(refine || action.equals("REVALIDATE"), "action");
        Set<String> keys = new HashSet<>(Arrays.asList("navigationContext", "sessionId", "operationId", "queryRef", "action"));
        if (type.equals("navigation_query")) {
            keys.add("stopIds");
            var stops = ids(fields, "stopIds");
            require(new HashSet<>(stops).size() == stops.size(), "duplicate stopId");
            if (refine) {
                keys.add("refinement");
                text(fields, "refinement");
            } else {
                keys.add("candidateIds");
                keys.add("evidenceRefs");
                require(ids(fields, "candidateIds").size() == stops.size(), "candidateIds");
                require(ids(fields, "evidenceRefs").size() == stops.size(), "evidenceRefs");
            }
        } else {
            keys.add("status");
            var status = id(fields, "status");
            if (status.equals("VALID") && refine) {
                keys.add("resolution");
                var result = resolution(object(fields, "resolution"));
                require(ref.turnId.equals(result.turnId) && ref.base.equals(result.base), "resolution identity");
            } else if (status.equals("VALID")) {
                keys.add("evidenceRefs");
                ids(fields, "evidenceRefs");
            } else require(keys("EXPIRED", "CHANGED", "UNAVAILABLE").contains(status), "status");
        }
        require(fields.keySet().equals(keys), "query fields");
    }

    private static Reference resolution(Map<?, ?> fields) {
        exact(fields, "turnId", "base", "kind", "purpose", "queryRef", "preferences", "requirements", "stops");
        require("RESOLVED".equals(fields.get("kind")), "kind");
        require(keys("NAVIGATE", "SEARCH", "PREVIEW").contains(id(fields, "purpose")), "purpose");
        id(fields, "queryRef");
        for (String field : Arrays.asList("preferences", "requirements")) {
            var values = array(fields, field, 0, 5);
            for (Object item : values) require(item instanceof String && PREFERENCES.contains(item), field);
            require(new HashSet<>(values).size() == values.size(), field);
        }
        var stopIds = new HashSet<String>();
        for (Object item : array(fields, "stops", 1, 5)) {
            Map<?, ?> stop = object(item);
            require(stopIds.add(id(stop, "stopId")), "duplicate stopId");
            if (stop.containsKey("savedRef")) {
                exact(stop, "stopId", "savedRef");
                require(keys("home", "work").contains(id(stop, "savedRef")), "savedRef");
            } else if (stop.containsKey("missing")) {
                exact(stop, "stopId", "missing");
                text(stop, "missing");
            } else {
                exact(stop, "stopId", "candidates");
                var ids = new HashSet<String>();
                for (Object candidate : array(stop, "candidates", 1, 3)) {
                    var poi = object(candidate);
                    exact(poi, "id", "name", "point", "evidenceRef");
                    require(ids.add(id(poi, "id")), "duplicate candidate");
                    id(poi, "evidenceRef");
                    text(poi, "name");
                    var point = object(poi, "point");
                    exact(point, "crs", "lat", "lon");
                    require(keys("WGS84", "GCJ02").contains(id(point, "crs")), "crs");
                    require(Math.abs(number(point, "lat")) <= 90 && Math.abs(number(point, "lon")) <= 180, "point");
                }
            }
        }
        return new Reference(id(fields, "turnId"), base(fields), null);
    }

    private static List<?> ids(Map<?, ?> fields, String key) {
        var items = array(fields, key, 1, 5);
        for (var id : items) require(id instanceof String && ID.matcher((String) id).matches(), key);
        return items;
    }

    private static List<?> array(Map<?, ?> fields, String key, int min, int max) {
        if (fields.get(key) instanceof List<?> list && list.size() >= min && list.size() <= max) return list;
        throw new IllegalArgumentException(key);
    }

    private static String text(Map<?, ?> map, String key) {
        if (map.get(key) instanceof String value && !value.trim().isEmpty() && value.length() <= 256) return value;
        throw new IllegalArgumentException(key);
    }

    private static String id(Map<?, ?> map, String key) {
        String value = text(map, key);
        require(ID.matcher(value).matches(), key);
        return value;
    }

    private static double number(Map<?, ?> map, String key) {
        if (map.get(key) instanceof Number n && Double.isFinite(n.doubleValue())) return n.doubleValue();
        throw new IllegalArgumentException(key);
    }

    private static Map<?, ?> object(Map<?, ?> map, String key) { return object(map.get(key)); }
    private static Map<?, ?> object(Object value) {
        if (value instanceof Map<?, ?> fields) return fields;
        throw new IllegalArgumentException("object");
    }
    private static Set<String> keys(String... keys) {
        return new HashSet<>(Arrays.asList(keys));
    }

    private static void exact(Map<?, ?> map, String... keys) {
        require(map.keySet().equals(keys(keys)), "unexpected or missing field");
    }
    private static void require(boolean valid, String key) {
        if (!valid) throw new IllegalArgumentException("Invalid navigation field: " + key);
    }
}
