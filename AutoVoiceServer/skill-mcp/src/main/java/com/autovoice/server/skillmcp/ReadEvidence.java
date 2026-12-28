package com.autovoice.server.skillmcp;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Set;

/** Only used for the source/version pairs approved when opening the request. */
final class ReadEvidence {
    static final String D = "get_current_datetime", W = "maps_weather";
    static final String ZONE = "Asia/Shanghai";
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final Set<String> CONDITIONS = Set.of("晴", "多云", "阴", "小雨", "中雨", "大雨", "暴雨",
            "雷阵雨", "阵雨", "雨夹雪", "小雪", "中雪", "大雪", "雾", "晴转多云", "小到中雨");

    enum Coverage { VERIFIED, MISSING }
    record Evidence(Coverage coverage, LocalDate target, String condition, Integer high, String reason) {}

    private static Evidence missing(LocalDate target, String reason) {
        return new Evidence(Coverage.MISSING, target, null, null, reason);
    }

    private static JsonNode object(String raw, int limit) {
        if (raw == null || raw.length() > limit) return null;
        try {
            JsonNode node = JSON.readTree(raw);
            return node != null && node.isObject() ? node : null;
        } catch (IOException malformed) { return null; }
    }

    // The frozen projection binds each name to one source and version.
    // Normalize date defaults. Weather accepts exactly one argument.
    static String key(String name, String args, int offset) {
        var node = object(args, 1024);
        if (node == null) return null;
        if (W.equals(name)) return node.size() == 1 ? node.path("city").textValue() : null;
        if (!D.equals(name)) return null;
        if (node.size() != (node.has("timezone") ? 1 : 0) + (node.has("offsetDays") ? 1 : 0)) return null;
        if (node.has("timezone") && !ZONE.equals(node.path("timezone").textValue())) return null;
        if (!node.has("offsetDays")) return offset == 0 ? D : null;
        return exact(node.path("offsetDays"), offset) ? D : null;
    }

    private static boolean exact(JsonNode n, int value) {
        return n.isIntegralNumber() && n.canConvertToInt() && n.intValue() == value;
    }

    static String weekday(LocalDate date) {
        return "周" + "一二三四五六日".charAt(date.getDayOfWeek().getValue() - 1);
    }

    static Evidence inspect(String tool, String args, String content, Instant anchor, int offset, boolean compareHigh) {
        LocalDate today = anchor.atZone(ZoneId.of(ZONE)).toLocalDate();
        LocalDate target = today.plusDays(offset);
        String key = key(tool, args, offset);
        var data = object(content, 32768);
        if (key == null || data == null) return missing(target, "invalid_data");
        if (D.equals(tool)) {
            String day = weekday(target);
            String value = data.path("weekday").asText("");
            if (!target.toString().equals(data.path("date").textValue()) || !ZONE.equals(data.path("timezone").textValue())
                    || !exact(data.path("offsetDays"), offset) || !(day.equals(value) || ("星期" + day.substring(1)).equals(value)))
                return missing(target, "date_mismatch");
            return new Evidence(Coverage.VERIFIED, target, null, null, "date_verified");
        }
        if (!key.equals(data.path("city").textValue()) || !today.toString().equals(data.path("today").textValue())
                || !data.path("forecasts").isArray()) return missing(target, "forecast_mismatch");
        JsonNode found = null;
        for (var item : data.path("forecasts")) {
            if (!target.toString().equals(item.path("date").textValue())) continue;
            if (found != null) return missing(target, "forecast_conflict");
            found = item;
        }
        if (found == null) return missing(target, "forecast_date_missing");
        if (compareHigh) {
            var high = found.path("high");
            if (!high.isIntegralNumber() || !high.canConvertToInt() || high.intValue() < -90 || high.intValue() > 60
                    || !Set.of("℃", "°C", "C").contains(found.path("unit").asText(""))) return missing(target, "high_missing");
            return new Evidence(Coverage.VERIFIED, target, null, high.intValue(), "high_verified");
        }
        String condition = found.path("condition").asText("");
        if (!CONDITIONS.contains(condition)) return missing(target, "condition_missing");
        return new Evidence(Coverage.VERIFIED, target, condition, null, "condition_verified");
    }
}
