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

    private static final Set<String> DAY_NIGHT_CONDITIONS = Set.of("少云", "晴间多云", "有风", "平静", "微风", "和风",
            "清风", "强风", "劲风", "疾风", "大风", "烈风", "风暴", "狂爆风", "飓风", "热带风暴", "霾", "中度霾",
            "重度霾", "严重霾", "强阵雨", "强雷阵雨", "雷阵雨并伴有冰雹", "大暴雨", "特大暴雨", "极端降雨",
            "毛毛雨", "细雨", "雨", "中到大雨", "大到暴雨", "暴雨到大暴雨", "大暴雨到特大暴雨", "冻雨",
            "阵雨夹雪", "雨雪天气", "阵雪", "暴雪", "雪", "小到中雪", "中到大雪", "大到暴雪", "浮尘", "扬沙",
            "沙尘暴", "强沙尘暴", "龙卷风", "浓雾", "强浓雾", "轻雾", "大雾", "特强浓雾", "热", "冷");
    private static final Set<String> DAY_NIGHT_FIELDS = Set.of("date", "week", "dayweather", "nightweather",
            "daytemp", "nighttemp", "daytemp_float", "nighttemp_float", "daywind", "nightwind", "daypower", "nightpower");
    private static final Set<String> WINDS = Set.of("东", "南", "西", "北", "东北", "东南", "西北", "西南",
            "无风向", "无持续风向", "旋转不定");

    enum ForecastFormat { DAILY, DAY_NIGHT }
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
        return inspect(tool, args, content, anchor, offset, compareHigh, ForecastFormat.DAILY);
    }

    static Evidence inspect(String tool, String args, String content, Instant anchor, int offset,
                            boolean compareHigh, ForecastFormat format) {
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
        if (format == ForecastFormat.DAY_NIGHT) return dayNight(data, key, today, target, compareHigh);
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

    private static Evidence dayNight(JsonNode data, String city, LocalDate today, LocalDate target, boolean compareHigh) {
        // Daytime and nighttime temperatures do not establish a daily high.
        if (compareHigh) return missing(target, "high_missing");
        var actual = data.path("city").textValue();
        var forecasts = data.path("forecasts");
        if (data.size() != 2 || !(city.equals(actual) || (city + "市").equals(actual)) || !forecasts.isArray())
            return missing(target, "forecast_mismatch");
        String condition = null;
        // A contiguous sequence anchored at Shanghai today also guarantees unique dates.
        LocalDate expected = today;
        for (var item : forecasts) {
            if (!expected.toString().equals(item.path("date").textValue())
                    || !Integer.toString(expected.getDayOfWeek().getValue()).equals(item.path("week").textValue())
                    || item.properties().stream().anyMatch(field ->
                            !DAY_NIGHT_FIELDS.contains(field.getKey()) || !field.getValue().isTextual()))
                return missing(target, "forecast_mismatch");
            if (!validPeriod(item, "day") || !validPeriod(item, "night")) return missing(target, "invalid_data");
            if (expected.equals(target)) {
                String day = item.get("dayweather").textValue();
                String night = item.get("nightweather").textValue();
                condition = day.equals(night) ? day : "白天" + day + "，夜间" + night;
            }
            expected = expected.plusDays(1);
        }
        return condition == null ? missing(target, "forecast_date_missing")
                : new Evidence(Coverage.VERIFIED, target, condition, null, "condition_verified");
    }

    private static boolean validPeriod(JsonNode item, String period) {
        String weather = item.path(period + "weather").asText("");
        if (!CONDITIONS.contains(weather) && !DAY_NIGHT_CONDITIONS.contains(weather)) return false;
        String temp = period + "temp", wind = period + "wind", power = period + "power";
        if (item.has(wind) && !WINDS.contains(item.path(wind).asText(""))) return false;
        if (item.has(power) && !item.path(power).asText("").matches("≤?[0-9]{1,2}(-[0-9]{1,2})?")) return false;
        if (!item.has(temp)) return !item.has(temp + "_float");
        String value = item.path(temp).textValue();
        if (value == null || !value.matches("-?[0-9]{1,2}")) return false;
        return !item.has(temp + "_float") || (value + ".0").equals(item.path(temp + "_float").textValue());
    }
}
