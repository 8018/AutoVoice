package com.autovoice.server.navigationcap;

import com.autovoice.server.contracts.StageGate;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.io.IOException;
import java.util.*;
import java.util.regex.Pattern;

/** Resolve real child POIs of one identified hub. Never synthesize an entrance at the parent coordinates. */
final class HubAccessPoints {
    private static final Pattern TERMINAL = Pattern.compile("(?:T(\\d+)(?:航站楼)?|(\\d+)号航站楼)");
    private static final Pattern RAIL = Pattern.compile(".*(?:[东南西北]广场|地下停车场|[东西南北]进站口|[东西南北]出站口|停车场|落客区|接客区)$");
    private final AmapRoutePreview.WebQuery maps;

    HubAccessPoints(AmapRoutePreview.WebQuery maps) { this.maps = maps; }

    ArrayNode expand(String city, ArrayNode roots, StageGate gate) {
        long deadline = System.nanoTime() + 2_500_000_000L;
        List<ArrayNode> groups = new ArrayList<>();
        for (JsonNode root : roots) groups.add(find(city, root, deadline, gate));
        ArrayNode result = JsonNodeFactory.instance.arrayNode();
        // Share the visible slots across stations before filling the remaining places.
        int[] counts = new int[groups.size()];
        int total = 0;
        for (int index = 0; index < 9; index++) {
            for (int i = 0; i < groups.size() && total < 9; i++) {
                if (groups.get(i).size() > index) { counts[i]++; total++; }
            }
        }
        for (int i = 0; i < groups.size(); i++)
            for (int j = 0; j < counts[i]; j++) result.add(groups.get(i).get(j));
        return result;
    }

    private ArrayNode find(String city, JsonNode root, long deadline, StageGate gate) {
        String hub = root.path("poiname").asText();
        boolean airport = hub.endsWith("机场");
        Map<String,JsonNode> points = new LinkedHashMap<>();
        Set<String> closed = new HashSet<>();
        for (String suffix : airport ? List.of("", "到达", "出发") : List.of("")) {
            long remaining = (deadline - System.nanoTime()) / 1_000_000;
            if (remaining < 100 || Thread.currentThread().isInterrupted()) {
                gate.start();
                break;
            }
            try {
                JsonNode data = maps.get("/v3/place/text", Map.of("keywords",hub + suffix,"city",city,
                        "citylimit","true","extensions","all","children","1","offset","25"), remaining, gate);
                if (!"1".equals(data.path("status").asText())) continue;
                for (JsonNode poi : data.path("pois")) {
                    String actual = poi.path("cityname").asText("");
                    if (!actual.isBlank() && !actual.replaceFirst("市$", "").equals(city.replaceFirst("市$", ""))) continue;
                    add(points, closed, root, hub, airport, poi);
                    if (poi.path("name").asText().strip().equals(hub)) {
                        for (JsonNode child : poi.path("children")) add(points, closed, root, hub, airport, child);
                    }
                }
            } catch (IOException unavailable) {
                StageGate.Revoked.rethrow(unavailable);
                // Keep already verified points. Never expose credential-bearing request URLs.
                break;
            }
        }
        ArrayNode result = JsonNodeFactory.instance.arrayNode();
        points.entrySet().stream().filter(e -> !closed.contains(e.getKey().split(":")[0]))
                .sorted(Comparator.comparing(e -> {
                    String key = e.getKey();
                    if (!airport) return key;
                    String[] parts = key.split(":");
                    return (parts[1].contains("国际") ? "2" : parts[1].startsWith("2") ? "3" : "1") + key;
                })).limit(9).forEach(e -> result.add(e.getValue()));
        return result;
    }

    private static void add(Map<String,JsonNode> points, Set<String> closed, JsonNode root,
                            String hub, boolean airport, JsonNode poi) {
        String name = poi.path("name").asText("").strip();
        if (!name.startsWith(hub) || name.equals(hub)) return;
        String tail = name.substring(hub.length()).replaceAll("[\\s()（）-]", "").toUpperCase(Locale.ROOT);
        if (tail.matches(".*(?:酒店|宾馆|检票|安检|商店|出租车|大巴|公交|地铁|员工|货运|专用|充电|网约车|贵宾).*")) return;
        String key;
        if (airport) {
            var m = TERMINAL.matcher(tail);
            if (!m.lookingAt()) return;
            String terminal = "T" + (m.group(1) == null ? m.group(2) : m.group(1));
            String part = tail.substring(m.end());
            if (part.matches("暂停营业|已关闭|停用")) { closed.add(terminal); return; }
            if (!part.isEmpty() && !part.matches("(?:国内|国际(?:/?港澳台)?|港澳台)?(?:到达|出发|接客区|落客区)")) return;
            String role = part.isEmpty() ? "2" : part.matches(".*(?:到达|接客区)") ? "0" : "1";
            key = terminal + ":" + role + part;
            name = hub + terminal + "航站楼" + part;
        } else {
            if (!RAIL.matcher(tail).matches() || tail.matches(".*(?:暂停|关闭|停用).*")) return;
            key = (tail.endsWith("广场") ? "0" : tail.endsWith("地下停车场") ? "1" :
                    tail.endsWith("停车场") ? "3" : "2") + tail;
        }
        String[] xy = poi.path("location").asText("").split(",");
        if (xy.length != 2) return;
        double lon, lat;
        try { lon = Double.parseDouble(xy[0]); lat = Double.parseDouble(xy[1]); }
        catch (NumberFormatException invalid) { return; }
        double distance = Math.hypot((lon-root.path("lon").asDouble()) * Math.cos(Math.toRadians(lat)),
                lat-root.path("lat").asDouble()) * 111_000;
        if (!Double.isFinite(distance) || distance > (airport ? 12000 : 3000) || distance < 1) return;
        points.putIfAbsent(key, JsonNodeFactory.instance.objectNode().put("poiname",name)
                .put("lon",lon).put("lat",lat));
    }
}
